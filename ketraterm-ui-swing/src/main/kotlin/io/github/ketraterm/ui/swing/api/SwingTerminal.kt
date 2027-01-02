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

import io.github.ketraterm.compat.KetraTermImeSupport
import io.github.ketraterm.host.HostPolicy
import io.github.ketraterm.input.api.TerminalInputEncoder
import io.github.ketraterm.input.event.TerminalKeyEvent
import io.github.ketraterm.input.event.TerminalModifiers
import io.github.ketraterm.input.event.TerminalMouseEvent
import io.github.ketraterm.input.event.TerminalPasteEvent
import io.github.ketraterm.protocol.TerminalPointerShape
import io.github.ketraterm.render.api.*
import io.github.ketraterm.render.cache.TerminalRenderCache
import io.github.ketraterm.session.*
import io.github.ketraterm.ui.swing.SessionMutationQueue
import io.github.ketraterm.ui.swing.SessionSettingsState
import io.github.ketraterm.ui.swing.RetainableHyperlinkPresentationContext
import io.github.ketraterm.ui.swing.ViewportResizeClock
import io.github.ketraterm.ui.swing.ViewportResizeCoalescer
import io.github.ketraterm.ui.swing.ViewportResizeDeadlineKind
import io.github.ketraterm.ui.swing.ViewportResizeRequestKind
import io.github.ketraterm.ui.swing.ViewportResizeScheduledHandle
import io.github.ketraterm.ui.swing.ViewportResizeScheduler
import io.github.ketraterm.ui.swing.ViewportResizeTarget
import io.github.ketraterm.ui.swing.ViewportResizeToken
import io.github.ketraterm.ui.swing.altResizeSparseCellLimit
import io.github.ketraterm.ui.swing.cleanupSwingResources
import io.github.ketraterm.ui.swing.hasRetainableVisibleContent
import io.github.ketraterm.ui.swing.hasVisibleImageContent
import io.github.ketraterm.ui.swing.visibleContentCellCount
import io.github.ketraterm.ui.swing.input.*
import io.github.ketraterm.ui.swing.preserveSwingFailure
import io.github.ketraterm.ui.swing.render.*
import io.github.ketraterm.ui.swing.search.TerminalSearchController
import io.github.ketraterm.ui.swing.search.TerminalSearchHost
import io.github.ketraterm.ui.swing.search.TerminalSearchState
import io.github.ketraterm.ui.swing.settings.*
import io.github.ketraterm.ui.swing.suggestion.*
import io.github.ketraterm.ui.swing.viewport.SwingViewportController
import io.github.ketraterm.ui.swing.viewport.TerminalScrollbarOverlay
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.*
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.awt.*
import java.awt.event.*
import java.awt.im.InputMethodRequests
import java.beans.PropertyChangeListener
import java.lang.Runnable
import java.util.concurrent.CopyOnWriteArraySet
import java.util.concurrent.atomic.AtomicBoolean
import javax.accessibility.*
import javax.swing.JComponent
import javax.swing.SwingUtilities
import javax.swing.Timer
import javax.swing.text.AttributeSet
import javax.swing.text.SimpleAttributeSet
import javax.swing.text.StyleConstants
import kotlin.coroutines.CoroutineContext
import kotlin.math.ceil
import kotlin.math.floor

/**
 * Reusable Swing terminal component.
 *
 * The component consumes published render-cache snapshots from a
 * [TerminalSession] and paints terminal rows without knowing which transport
 * produced the bytes. Hosts own session creation, process lifecycle, and
 * connector choice outside this component.
 * One controlling view per session is supported: settings, grid dimensions,
 * and the published viewport belong to the session. Binding multiple components
 * does not create independently configured or independently scrolling views.
 *
 * Component state belongs to the Swing Event Dispatch Thread (EDT). Access it
 * on the EDT unless a method explicitly documents another threading contract.
 * Snapshot access and dispatch to the EDT are specified by each public method.
 *
 * Component or font/settings changes that resize the bound session's grid clear
 * selection and stop selection dragging. Selection uses physical cell coordinates;
 * unchanged grid dimensions preserve it.
 *
 * After closure, the view preserves the final grid, active buffer, palette, and selection.
 * Width changes clip columns without reflow. Height changes show a bottom-anchored window
 * over retained rows. Scrolling includes grid rows hidden above a shorter view.
 * Font changes affect only presentation. No transport work or session restart occurs.
 *
 * A focused terminal paints the application's cursor shape and blink state.
 * Without keyboard focus blocks become steady outlines; bars and underlines stay steady, preserving application
 * cursor visibility and viewport clipping. Focus never changes the session's cursor style.
 *
 * Construct on the EDT. Other operations follow their individual threading contracts.
 *
 * @param settingsProvider provider for immutable settings snapshots.
 * @param hostServices host-provided non-render services.
 */
public open class SwingTerminal
    internal constructor(
        private val settingsProvider: SwingSettingsProvider,
        private val hostServices: SwingHostServices,
        searchDispatcher: CoroutineDispatcher,
        hyperlinkDispatcher: CoroutineDispatcher = Dispatchers.Default,
        private val pointerPosition: (JComponent) -> Point? = {
            if (it.isShowing && !GraphicsEnvironment.isHeadless()) it.mousePosition else null
        },
        private val suggestionDispatcher: CoroutineDispatcher? = null,
        mutationDispatcher: CoroutineDispatcher = Dispatchers.Default,
    ) : JComponent(),
        SwingScrollbarScroller,
        Accessible {
        @JvmOverloads
        public constructor(
            settingsProvider: SwingSettingsProvider = SwingSettingsProvider { SwingSettings() },
            hostServices: SwingHostServices = SwingHostServices(),
        ) : this(settingsProvider, hostServices, Dispatchers.Default)

        init {
            check(SwingUtilities.isEventDispatchThread()) { "Terminal construction requires the EDT" }
        }

        private var terminalAccessibility: AccessibleTerminal? = null

        /**
         * Returns the standard Swing accessibility context. Calls may originate outside the EDT.
         *
         * Accessible text describes the applied visible rows in logical order, including blank cells.
         * Indices count UTF-16 units. Soft wraps join rows; hard boundaries add a newline.
         * History outside the viewport, decorations, and suggestion overlays are excluded.
         * Character bounds use the shared bidi geometry and include complete wide glyphs and clusters.
         * Newlines have empty bounds. The caret is -1 when it is hidden or outside the viewport.
         * Linear selection is clipped to this text. Rectangular selections have no contiguous text range.
         * Text is read-only; terminal input continues through the session.
         *
         * Text calls marshal synchronously to the EDT. Notifications coalesce on the EDT after frame application.
         * Intermediate frames need not produce separate events. Host names and descriptions remain host-owned.
         * Session closure retains visible output. Unbinding and disposal clear accessible text.
         * Accessibility creates no text snapshots until this context is requested.
         */
        override fun getAccessibleContext(): AccessibleContext =
            accessibilityOnEdt {
                terminalAccessibility ?: AccessibleTerminal().also {
                    terminalAccessibility = it
                    accessibleContext = it
                }
            }

        /** Returns the input method requests hook used for IME activation and candidate placement. */
        override fun getInputMethodRequests(): InputMethodRequests = KetraTermImeSupport.getRequests(this)

        private fun <T> accessibilityOnEdt(action: () -> T): T {
            if (SwingUtilities.isEventDispatchThread()) return action()
            var result: Result<T>? = null
            try {
                SwingUtilities.invokeAndWait { result = runCatching(action) }
            } catch (failure: InterruptedException) {
                Thread.currentThread().interrupt()
                throw IllegalStateException("Interrupted while reading terminal accessibility", failure)
            }
            return checkNotNull(result).getOrThrow()
        }

        private inner class AccessibleTerminal :
            AccessibleJComponent(),
            AccessibleText {
            private val defaultName = SwingTerminalMessages.forLocale().message("terminal.accessibleName")
            private var snapshot: TerminalAccessibleSnapshot? = null
            private var notified = TerminalAccessibleSnapshot.EMPTY
            private val observers = HashMap<PropertyChangeListener, Int>()
            private var frameSource = bindingIdentity
            private var frameGeneration = renderCache.frameGeneration
            private var frameColumns = renderCache.columns
            private var frameRows = renderCache.rows
            private var frameScrollbackOffset = renderCache.scrollbackOffset
            private var revision = 0L
            private var notificationPending = false
            private val notification = Runnable { notifyChanges() }

            override fun addPropertyChangeListener(listener: PropertyChangeListener?) =
                accessibilityOnEdt {
                    if (listener == null) return@accessibilityOnEdt
                    if (observers.isEmpty()) notified = current()
                    super.addPropertyChangeListener(listener)
                    observers[listener] = (observers[listener] ?: 0) + 1
                }

            override fun removePropertyChangeListener(listener: PropertyChangeListener?) =
                accessibilityOnEdt {
                    if (listener == null) return@accessibilityOnEdt
                    super.removePropertyChangeListener(listener)
                    val count = observers[listener] ?: return@accessibilityOnEdt
                    if (count == 1) observers.remove(listener) else observers[listener] = count - 1
                    if (observers.isEmpty()) notified = TerminalAccessibleSnapshot.EMPTY
                }

            fun frameChanged() {
                if (frameSource === bindingIdentity &&
                    frameGeneration == renderCache.frameGeneration &&
                    frameColumns == renderCache.columns &&
                    frameRows == renderCache.rows &&
                    frameScrollbackOffset == renderCache.scrollbackOffset
                ) {
                    return
                }
                frameSource = bindingIdentity
                frameGeneration = renderCache.frameGeneration
                frameColumns = renderCache.columns
                frameRows = renderCache.rows
                frameScrollbackOffset = renderCache.scrollbackOffset
                invalidate()
            }

            override fun getAccessibleName(): String = accessibilityOnEdt { super.getAccessibleName() ?: defaultName }

            override fun getAccessibleRole(): AccessibleRole = AccessibleRole.TEXT

            override fun getAccessibleText(): AccessibleText = this

            override fun getAccessibleStateSet(): AccessibleStateSet =
                accessibilityOnEdt {
                    super.getAccessibleStateSet().also { it.add(AccessibleState.MULTI_LINE) }
                }

            override fun getCharCount(): Int = accessibilityOnEdt { current().text.length }

            override fun getCaretPosition(): Int = accessibilityOnEdt { current().caret }

            override fun getSelectionStart(): Int = accessibilityOnEdt { current().selectionStart }

            override fun getSelectionEnd(): Int = accessibilityOnEdt { current().selectionEnd }

            override fun getSelectedText(): String? =
                accessibilityOnEdt {
                    val value = current()
                    if (value.selectionStart < 0 || value.selectionStart == value.selectionEnd) {
                        null
                    } else {
                        value.text.substring(value.selectionStart, value.selectionEnd)
                    }
                }

            override fun getAtIndex(
                part: Int,
                index: Int,
            ): String? =
                accessibilityOnEdt {
                    current().textAt(part, index, 0, this@SwingTerminal.locale)
                }

            override fun getBeforeIndex(
                part: Int,
                index: Int,
            ): String? =
                accessibilityOnEdt {
                    current().textAt(part, index, -1, this@SwingTerminal.locale)
                }

            override fun getAfterIndex(
                part: Int,
                index: Int,
            ): String? =
                accessibilityOnEdt {
                    current().textAt(part, index, 1, this@SwingTerminal.locale)
                }

            override fun getIndexAtPoint(point: Point?): Int =
                accessibilityOnEdt {
                    if (point == null) return@accessibilityOnEdt -1
                    val value = current()
                    val position = Point()
                    if (!copyCellPositionAt(point.x, point.y, position)) -1 else value.indexAt(position.x, position.y)
                }

            override fun getCharacterBounds(index: Int): Rectangle =
                accessibilityOnEdt {
                    val cell = current().cellAt(index)
                    val bounds = Rectangle()
                    if (cell < 0) return@accessibilityOnEdt bounds
                    val row = (cell ushr 32).toInt()
                    val column = cell.toInt()
                    copyCellBounds(column, row, bounds)
                    if (renderCache.flags[renderCache.rowOffset(row) + column] and TerminalRenderCellFlags.WIDE_LEADING != 0) {
                        val trailing = Rectangle()
                        if (copyCellBounds(column + 1, row, trailing)) {
                            if (bounds.isEmpty) bounds.bounds = trailing else bounds.add(trailing)
                        }
                    }
                    bounds
                }

            override fun getCharacterAttribute(index: Int): AttributeSet? =
                accessibilityOnEdt {
                    val cell = current().cellAt(index)
                    if (cell < 0) return@accessibilityOnEdt null
                    val row = (cell ushr 32).toInt()
                    val word = renderCache.attrWords[renderCache.rowOffset(row) + cell.toInt()]
                    SimpleAttributeSet().also {
                        StyleConstants.setFontFamily(it, settings.font.family)
                        StyleConstants.setFontSize(it, settings.font.size)
                        StyleConstants.setBold(it, TerminalRenderAttrs.isBold(word))
                        StyleConstants.setItalic(it, TerminalRenderAttrs.isItalic(word))
                        StyleConstants.setUnderline(it, TerminalRenderAttrs.underlineStyle(word) != 0)
                        StyleConstants.setStrikeThrough(it, TerminalRenderAttrs.isStrikethrough(word))
                    }
                }

            fun invalidate() {
                snapshot = null
                revision++
                if (!notificationPending && observers.isNotEmpty()) {
                    notificationPending = true
                    SwingUtilities.invokeLater(notification)
                }
            }

            private fun current(): TerminalAccessibleSnapshot {
                snapshot?.let { return it }
                if (disposed || session == null || !renderCache.hasFrame) {
                    return TerminalAccessibleSnapshot.EMPTY.also { snapshot = it }
                }
                var firstRow = -1
                var lastRow = -1
                val bounds = Rectangle()
                for (row in 0 until renderCache.rows) {
                    val column = visualGeometry.bidiLayout.row(renderCache, row)?.logicalColumn(0) ?: 0
                    if (copyCellBounds(column, row, bounds)) {
                        if (firstRow < 0) firstRow = row
                        lastRow = row
                    }
                }
                val value =
                    if (firstRow < 0) {
                        TerminalAccessibleSnapshot.EMPTY
                    } else {
                        TerminalAccessibleSnapshot.capture(
                            renderCache,
                            firstRow,
                            lastRow,
                            selectionController.getViewportSelection(renderCache),
                        )
                    }
                snapshot = value
                return value
            }

            private fun notifyChanges() {
                notificationPending = false
                if (observers.isEmpty()) return
                val value = current()
                val previous = notified
                notified = value
                val deliveredRevision = revision
                if (previous.text != value.text) {
                    var firstChange = 0
                    val limit = minOf(previous.text.length, value.text.length)
                    while (firstChange < limit && previous.text[firstChange] == value.text[firstChange]) firstChange++
                    firePropertyChange(ACCESSIBLE_TEXT_PROPERTY, null, firstChange)
                }
                if (revision != deliveredRevision) return
                if (previous.caret != value.caret) firePropertyChange(ACCESSIBLE_CARET_PROPERTY, previous.caret, value.caret)
                if (revision != deliveredRevision) return
                if (previous.selectionStart != value.selectionStart ||
                    previous.selectionEnd != value.selectionEnd ||
                    previous.text != value.text &&
                    value.selectionStart != value.selectionEnd
                ) {
                    firePropertyChange(ACCESSIBLE_SELECTION_PROPERTY, null, null)
                }
                if (revision != deliveredRevision) return
                firePropertyChange(ACCESSIBLE_VISIBLE_DATA_PROPERTY, null, null)
            }
        }

        private val chrome = SwingTerminalChrome()
        private var session: TerminalSession? = null
        private var bindingIdentity = AtomicBoolean(false)

        // The lock protects the worker's pending flag/latest captured anchor and short EDT frame reads.
        // Resize, decode and EDT dispatch never run while the worker holds it.
        private val resizePublicationLock = Any()
        private var resizeResultPending = false

        // Publication watermark and interaction revision belong to the EDT.
        private var resizePublicationSession: TerminalSession? = null
        private var resizePublicationGeneration = 0L
        private var viewportInteractionRevision = 0L
        private var resizeAnchorBinding: AtomicBoolean? = null
        private var resizeAnchorOffset = 0
        private var resizeAnchorLineId = 0L
        private var resizeAnchorRevision = 0L

        // Reused only by EDT scroll capture; the worker consumes its primitive result under the lock.
        private val resizeAnchorConsumer = TerminalRenderFrameConsumer { frame -> resizeAnchorLineId = frame.lineId(0) }
        private var retainedViewport: RetainedFrameViewport? = null
        private var disposed: Boolean = false
        private var settings: SwingSettings = settingsProvider.currentSettings()

        private var sessionSettings = SessionSettingsState()
        private var settingsReloadRevision = 0L
        private var settingsApplied = true
        private var metrics: SwingMetrics = buildMetrics(settings)
        private var terminalFocused: Boolean = false
        internal var cursorBlinkVisible: Boolean = true
        private var lastResizedColumns: Int = NO_RESIZE_DIMENSION
        private var lastResizedRows: Int = NO_RESIZE_DIMENSION
        private var lastResizedPixelWidth: Int = NO_RESIZE_DIMENSION
        private var lastResizedPixelHeight: Int = NO_RESIZE_DIMENSION

        internal fun setViewportResizeTimingHooks(
            clock: ViewportResizeClock,
            scheduler: ViewportResizeScheduler,
        ) {
            viewportResizeClock = clock
            viewportResizeScheduler = scheduler
        }

        internal fun refreshRenderCacheForTest(live: Boolean = false) {
            val bound = session ?: return
            refreshRenderCacheFromSession(bound, live)
        }

        internal fun handlePublishedFrameForTest() {
            handlePublishedFrameOnEdt()
        }

        internal val renderCacheForTest: TerminalRenderCache get() = renderCache
        internal val outstandingViewportResizeRequestsForTest: Int get() = resizeCoalescer.outstandingCount
        internal val installedViewportResizeTargetForTest: ViewportResizeTarget? get() = resizeCoalescer.lastInstalledTarget()
        internal val pendingViewportResizeTargetForTest: ViewportResizeTarget? get() = resizeCoalescer.pendingObservation?.target
        internal val pendingViewportRetryAtForTest: Long? get() = resizeCoalescer.retryScheduledAt
        internal fun usesStaleAltResizePaintingForTest(): Boolean = shouldPaintStaleAltResizeFrameOnEdt()
        internal val altResizeEmptyHoldActiveForTest: Boolean get() = altResizeEmptyHoldToken != 0L
        internal val altResizeEmptyHoldDeadlineForTest: Long?
            get() = if (altResizeEmptyHoldToken != 0L) altResizeEmptyHoldDeadline else null
        internal fun shouldRejectAltResizeEmptyCandidateForTest(
            candidate: TerminalRenderCache,
            allowExpiredToken: Long = 0L,
        ): Boolean = shouldRejectAltResizeEmptyCandidateOnEdt(candidate, allowExpiredToken)
        internal fun evaluateCandidateFrameForTest(
            candidate: TerminalRenderCache,
            live: Boolean = false,
        ): Boolean =
            evaluateCandidateFrameOnEdt(
                candidate,
                closed = false,
                live = live,
                allowExpiredAltResizeEmptyToken = 0L,
            ) is CandidateFrameDecision.Accepted

        // EDT-owned outstanding requests prevent cached-size checks from losing a resize back to the installed size.
        private var pendingGeometryRequests = 0
        internal var viewportResizeClock: ViewportResizeClock = ViewportResizeClock { System.nanoTime() / 1_000_000L }
        internal var viewportResizeScheduler: ViewportResizeScheduler =
            io.github.ketraterm.ui.swing.SwingViewportResizeScheduler
        private val resizeCoalescer =
            ViewportResizeCoalescer(
                clock = ViewportResizeClock { viewportResizeClock.nowMillis() },
                scheduler = ViewportResizeScheduler { delay, action -> viewportResizeScheduler.schedule(delay, action) },
                onDeadline = { kind, target, _ -> onViewportResizeDeadlineOnEdt(kind, target) },
            )
        private var geometryStackDepth = 0
        private var geometryEvaluationRequested = false
        private var geometryEvaluationDriving = false
        private var geometryNeedsRecoveryRetry = false
        private var rejectionWaitingForOutstanding = false
        private var automaticRetryDeadlineReady = false
        private var automaticRetryDeadlineTarget: ViewportResizeTarget? = null
        private var lastInstalledFrameResizeSequence = 0L
        private var installedFrameBinding: Any? = null
        private var altResizeStaleHold = false
        private var altResizeEmptyHoldToken = 0L
        private var altResizeEmptyHoldGeneration = 0L
        private var altResizeEmptyHoldBinding: Any? = null
        private var altResizeEmptyHoldPhase = 0L
        private var altResizeEmptyHoldSequence = 0L
        private var altResizeEmptyHoldLive = false
        private var altResizeEmptyHoldDeadline = 0L
        private var altResizeEmptyHoldScheduled: ViewportResizeScheduledHandle? = null

        private enum class InitialBindState { NONE, AWAITING_POSITIVE_SIZE, PENDING, ACKNOWLEDGED }

        private var initialBindState = InitialBindState.NONE
        private var initialBindBinding: Any? = null
        private var initialBindTarget: ViewportResizeTarget? = null
        private var initialBindCallback: ((Throwable?) -> Unit)? = null
        private var initialBindCallbackDelivered = false
        private var initialBindToken: ViewportResizeToken? = null
        private val unbindRunnable = Runnable { unbindOnEdt() }
        private val componentJob = SupervisorJob()
        private val uiCoroutineDispatcher =
            object : CoroutineDispatcher() {
                override fun isDispatchNeeded(context: CoroutineContext): Boolean = !SwingUtilities.isEventDispatchThread()

                override fun dispatch(
                    context: CoroutineContext,
                    block: Runnable,
                ) {
                    hostServices.uiDispatcher.dispatch(block)
                }
            }
        private val componentScope =
            CoroutineScope(componentJob + uiCoroutineDispatcher + CoroutineName("swing-terminal"))
        private val mutationFailureHandler: (Throwable?) -> Unit = ::reportSessionMutationFailure
        private val sessionMutations = SessionMutationQueue(componentScope, mutationDispatcher, uiCoroutineDispatcher)
        private val textExtractionDispatcher = searchDispatcher
        private val textExtractionMutex = Mutex()
        private var copyJob: Job? = null
        private var pasteJob: Job? = null
        private var clipboardPasteScope: TerminalSession.ClipboardPasteScope? = null
        private var glyphRendererBinding: AutoCloseable? = null
        private var hyperlinkJob: Job? = null
        private var bindingJob: Job? = null
        private var suggestionScope: CoroutineScope? = null
        private var suggestionFailureHandler: SwingShellSuggestionFailureHandler = SwingShellSuggestionFailureHandler.LOGGING
        private var activeSuggestionInteraction: SwingShellSuggestionInteraction? = null
        private var inlineShellSuggestion: InlineShellSuggestion? = null
        private val inlineSuggestionPresentation = MutableStateFlow<SwingShellSuggestionSnapshot?>(null)

        /**
         * Current managed inline publication when its ghost text can be displayed, otherwise null.
         * This read-only state includes rendering eligibility, not merely provider availability.
         * Updates are conflated; collectors must not infer acceptance from disappearance. Rendering-only
         * presentations have no managed publication. Observing this state does not change input routing.
         */
        @ExperimentalShellSuggestionsApi
        public val inlineShellSuggestionPresentation: StateFlow<SwingShellSuggestionSnapshot?> = inlineSuggestionPresentation.asStateFlow()

        private var inlineObservationJob: Job? = null
        private var inlineCompositionActive = false
        private var popupCompletionCommand: String? = null
            set(value) {
                popupCompletionObservation?.cancel()
                popupCompletionObservation = null
                field = value
            }
        private var popupCompletionObservation: Job? = null
        private var suggestionKeymap = hostServices.shellSuggestionKeymap
        private val inlineRequests by lazy {
            InlineShellSuggestionController(
                componentScope,
                suggestionDispatcher ?: Dispatchers.Default,
                session = { session },
                eligible = ::isInlineSuggestionEligibleOnEdt,
                present = { expected, suffix -> presentInlineShellSuggestionRendering(expected, suffix, null) },
                hide = { clearInlineShellSuggestionRendering() },
                visible = { inlineShellSuggestion != null },
                popupOwnsInput = {
                    shellSuggestionController?.isBrowsing == true ||
                        activeSuggestionInteraction?.let { it.isActive && it.hasExplicitSelection } == true ||
                        popupCompletionCommand?.let { it == session?.activeShellCommandLine()?.commandText } == true
                },
                onAccepting = {
                    automaticSuggestionsSuppressed = true
                    cancelAndHideShellSuggestionsOnEdt("Inline suggestion acceptance started")
                    suggestionScheduler?.onInvalidated()
                    inlineSuggestionScheduler?.onInvalidated()
                },
                failure = { interaction, error -> suggestionFailureHandler.onSuggestionFailure(interaction.request, error) },
            )
        }
        private var suggestionRevision = 0L
        private var shellSuggestionProvider: SwingShellSuggestionProvider? = null
        private var sharedSuggestionPopupEnabled: Boolean? = null
        private var sharedSuggestionPresentation: SharedShellSuggestionPresentation? = null
        private var inlineShellSuggestionProvider: SwingInlineShellSuggestionProvider? = null
        private var shellSuggestionTarget: SwingShellSuggestionTarget? = null
        private var suggestionConfigurationRevision = 0L
        private var suggestionScheduler: SwingShellSuggestionScheduler? = null
        private var inlineSuggestionScheduler: SwingShellSuggestionScheduler? = null
        private var inlineSuggestionEligible = false
        private var suggestionAnchorColumn = 0
        private var suggestionAnchorRow = 0
        private var activeSuggestionIsAutomatic: Boolean = false
        private var activeSuggestionTarget: SwingShellSuggestionTarget? = null
        private val suggestionInvalidationListeners = CopyOnWriteArraySet<SwingShellSuggestionInvalidationListener>()
        private val suggestionEligibilityListeners = CopyOnWriteArraySet<SwingShellSuggestionEligibilityListener>()
        private val automaticSuggestionEligible = AtomicBoolean(settings.smartSuggestionsEnabled && settings.shellSuggestionsEnabled)

        // Callbacks may reenter the component; the revision prevents obsolete notifications.
        private var automaticSuggestionEligibilityRevision = 0L

        internal val hasActiveRenderBinding: Boolean
            get() = bindingJob?.isActive == true

        internal val isCoroutineScopeActive: Boolean
            get() = componentJob.isActive

        private val visualGeometry = TerminalVisualViewportGeometry()
        private val suggestionAnchorBounds = Rectangle()
        private val painter = GridPainter(hostServices.fontResolver, visualGeometry.bidiLayout, chrome)
        private val visualBellController =
            TerminalVisualBellController {
                repaint()
            }
        private val viewportController =
            SwingViewportController(
                hostServices.viewportListener,
                chrome,
                smoothScrolling = settings.smoothScrolling,
            ) { renderMappingChanged, scrollComplete ->
                handleViewportScrollOnEdt(renderMappingChanged, scrollComplete)
            }
        private val renderCache =
            TerminalRenderCache(
                columns = settings.columns,
                rows = settings.rows,
                rowCapacityReserve = TRANSIENT_RENDER_ROW_RESERVE,
            )
        private val liveCandidateRenderCache = TerminalRenderCache(settings.columns, settings.rows)
        private val shellIntegrationDecorations = TerminalShellIntegrationViewportDecorations()
        private val scrollbarOverlay = TerminalScrollbarOverlay(chrome)
        private val stickyCommandHeader = StickyCommandHeader(chrome, hostServices.fontResolver)
        private var promptProjection: PromptDividerLayout? = null
        private val promptRetained: (Long) -> Boolean = { lineId ->
            session?.let { promptAnalysis.isPromptRetained(it, it.shellIntegrationState, renderCache, lineId) } == true
        }
        private val promptAnalysis =
            PromptDecorationAnalysis(componentScope, searchDispatcher) {
                val bound = session
                if (!disposed && bound != null && renderCache.hasFrame && !isResizePublicationPending()) {
                    refreshShellIntegrationDecorations(bound)
                    if (renderCache.scrollbackOffset != viewportController.requestedOffset) requestRenderFromSession(bound)
                    publishViewportState(renderCache.historySize)
                    renderFrameController.repaintFrame(forceFullRepaint = true)
                }
            }
        private var hoveredPromptMarkerRow: Int = NO_PROMPT_MARKER_ROW
        private var hyperlinkCursor: Cursor = DEFAULT_CURSOR
        private val terminalMouseListener =
            object : MouseAdapter() {
                override fun mousePressed(event: MouseEvent) {
                    if (handleScrollbarOverlayPressed(event)) return
                    if (stickyCommandHeader.contains(event.x, event.y)) {
                        requestFocusInWindow()
                        stickyCommandHeader.press(event.button)
                        event.consume()
                        return
                    }
                    mouseController.mouseListener.mousePressed(event)
                }

                override fun mouseReleased(event: MouseEvent) {
                    if (stickyCommandHeader.ownsButton(event.button)) {
                        val target = stickyCommandHeader.release(event.x, event.y, event.button)
                        if (target != 0) commandInteractionController.revealCommand(target)
                        event.consume()
                        return
                    }
                    if (handleScrollbarOverlayReleased(event)) return
                    if (stickyCommandHeader.contains(event.x, event.y) && !mouseController.hasPressedButtons) {
                        event.consume()
                        return
                    }
                    if (isInScrollbarOverlayGutter(event) && !mouseController.hasPressedButtons) {
                        event.consume()
                        return
                    }
                    mouseController.mouseListener.mouseReleased(event)
                    refreshHyperlinkHover()
                }

                override fun mouseExited(event: MouseEvent) {
                    stickyCommandHeader.clearHover()
                    if (hostServices.scrollbarOverlayEnabled && scrollbarOverlay.handleExited()) repaint()
                    mouseController.mouseListener.mouseExited(event)
                }
            }
        private val terminalMouseMotionListener =
            object : MouseMotionAdapter() {
                override fun mouseDragged(event: MouseEvent) {
                    if (handleScrollbarOverlayDragged(event)) return
                    if (stickyCommandHeader.gestureActive) {
                        stickyCommandHeader.drag(event.x, event.y)
                        if (!mouseController.hasPressedButtons) {
                            event.consume()
                            return
                        }
                    }
                    if (isInScrollbarOverlayGutter(event)) {
                        event.consume()
                        return
                    }
                    mouseController.mouseMotionListener.mouseDragged(event)
                }

                override fun mouseMoved(event: MouseEvent) {
                    val changed =
                        hostServices.scrollbarOverlayEnabled &&
                            scrollbarOverlay.handleMoved(
                                x = event.x,
                                y = event.y,
                                settings = settings,
                                activeBuffer = renderCache.activeBuffer,
                                componentWidth = width,
                                componentHeight = height,
                            )
                    if (changed) repaint()
                    if (hostServices.scrollbarOverlayEnabled && scrollbarOverlay.hovered) {
                        clearPointerHover()
                        return
                    }
                    stickyCommandHeader.updatePointer(event.x, event.y)
                    if (stickyCommandHeader.hovered) {
                        clearPointerHover(forgetPointer = false)
                        updatePointerCursor()
                        return
                    }
                    mouseController.mouseMotionListener.mouseMoved(event)
                }
            }

        private val selectionController =
            TerminalSelectionController(
                object : TerminalSelectionHost {
                    override val settings: SwingSettings get() = this@SwingTerminal.settings
                    override val metrics: SwingMetrics get() = this@SwingTerminal.metrics
                    override val renderCache: TerminalRenderCache get() = this@SwingTerminal.renderCache
                    override val contentYOffset: Double get() = this@SwingTerminal.visualGeometry.contentOriginY
                    override val componentWidth: Int get() = this@SwingTerminal.width
                    override val componentHeight: Int get() = this@SwingTerminal.height

                    override fun cellAt(
                        x: Int,
                        y: Int,
                    ): Long = this@SwingTerminal.cellAt(x, selectionPointerY(x, y), this@SwingTerminal.renderCache)

                    override fun visualCellAt(
                        x: Int,
                        y: Int,
                    ): Long = this@SwingTerminal.visualCellAt(x, selectionPointerY(x, y), this@SwingTerminal.renderCache)

                    override fun scrollViewportByRows(deltaRows: Int): Boolean = viewportController.scrollByRows(deltaRows)

                    override fun repaint() = this@SwingTerminal.repaint()

                    override fun copySelection() {
                        copySelectionToClipboard()
                    }

                    override fun requestFocusInWindow(): Boolean = this@SwingTerminal.requestFocusInWindow()
                },
            )

        private val commandInteractionController =
            TerminalCommandInteractionController(
                object : TerminalCommandInteractionHost {
                    override val session: TerminalSession? get() = this@SwingTerminal.session
                    override val renderCache: TerminalRenderCache get() = this@SwingTerminal.renderCache

                    override fun cellAt(
                        x: Int,
                        y: Int,
                        cache: TerminalRenderCache,
                    ): Long = this@SwingTerminal.cellAt(x, y, cache)

                    override fun commandNavigationAnchorRow(): Int = this@SwingTerminal.commandNavigationAnchorRow()

                    override fun refreshRenderCacheFromSession(session: TerminalSession) =
                        this@SwingTerminal.refreshRenderCacheFromSession(session)

                    override fun refreshShellIntegrationDecorations(session: TerminalSession): Boolean =
                        this@SwingTerminal.refreshShellIntegrationDecorations(session)

                    override fun selectAbsoluteRows(
                        startAbsoluteRow: Long,
                        endAbsoluteRow: Long,
                        columns: Int,
                    ) = this@SwingTerminal.selectionController.selectAbsoluteRows(startAbsoluteRow, endAbsoluteRow, columns)

                    override fun scrollToAbsoluteRow(
                        row: Long,
                        center: Boolean,
                    ): Boolean = this@SwingTerminal.scrollToAbsoluteRowOnEdt(row, center)

                    override fun repaint() = this@SwingTerminal.repaint()
                },
            )

        private val hyperlinkDiscoveryController: TerminalHyperlinkDiscoveryController =
            TerminalHyperlinkDiscoveryController(
                host =
                    object : TerminalHyperlinkDiscoveryHost {
                        override val renderCache: TerminalRenderCache get() = this@SwingTerminal.renderCache
                        override val hyperlinkDetector: SwingHyperlinkDetector
                            get() = this@SwingTerminal.hostServices.hyperlinkDetector
                        override val hyperlinkSource get() = this@SwingTerminal.session

                        override fun hyperlinksChanged() = refreshHyperlinkHover()

                        override fun repaintHyperlinkSpan(
                            startRow: Int,
                            startColumn: Int,
                            endRow: Int,
                            endColumn: Int,
                        ) = this@SwingTerminal.repaintHyperlinkSpan(startRow, startColumn, endRow, endColumn)
                    },
                scope = componentScope,
                analysisDispatcher = hyperlinkDispatcher,
            )
        private val hyperlinkController: TerminalHyperlinkController =
            TerminalHyperlinkController(
                object : TerminalHyperlinkHost {
                    override val renderCache: TerminalRenderCache get() = this@SwingTerminal.renderCache
                    override var cursor: Cursor
                        get() = hyperlinkCursor
                        set(value) {
                            hyperlinkCursor = value
                            updatePointerCursor()
                        }

                    override fun cellAt(
                        x: Int,
                        y: Int,
                    ): Long =
                        if (isPromptDividerAt(x, y)) packCell(0, -1) else this@SwingTerminal.cellAt(x, y, this@SwingTerminal.renderCache)

                    override fun repaintHyperlinkSpan(
                        startRow: Int,
                        startColumn: Int,
                        endRow: Int,
                        endColumn: Int,
                    ) = this@SwingTerminal.repaintHyperlinkSpan(startRow, startColumn, endRow, endColumn)

                    override fun hyperlinkIdAt(
                        row: Int,
                        column: Int,
                    ): Int = hyperlinkDiscoveryController.hyperlinkIdAt(row, column, this@SwingTerminal.renderCache)

                    override fun isHyperlinkResolvable(hyperlinkId: Int): Boolean = this@SwingTerminal.isHyperlinkResolvable(hyperlinkId)

                    override fun openHyperlink(hyperlinkId: Int): Boolean = this@SwingTerminal.openHyperlink(hyperlinkId)

                    override fun openHyperlink(
                        hyperlinkId: Int,
                        event: MouseEvent,
                    ): Boolean = this@SwingTerminal.openHyperlink(hyperlinkId, event)

                    override fun hyperlinkActivation(hyperlinkId: Int): SwingHyperlinkActivation =
                        if (hyperlinkId > 0) {
                            settings.osc8HyperlinkActivation
                        } else {
                            hyperlinkDiscoveryController.discoveredHyperlink(hyperlinkId, renderCache)?.activation
                                ?: SwingHyperlinkActivation.MODIFIER
                        }

                    override fun hyperlinkAction(hyperlinkId: Int): SwingHyperlinkAction? =
                        hyperlinkDiscoveryController.discoveredHyperlink(hyperlinkId, renderCache)?.action

                    override fun hyperlinkOccurrence(hyperlinkId: Int): TerminalHyperlinkOccurrence? {
                        if (hyperlinkId > 0) {
                            val uri = session?.hyperlinkUri(hyperlinkId) ?: return null
                            return TerminalHyperlinkOccurrence(uri = uri)
                        }
                        if (hyperlinkId < 0) {
                            val link = hyperlinkDiscoveryController.discoveredHyperlink(hyperlinkId, renderCache) ?: return null
                            return TerminalHyperlinkOccurrence(
                                uri = link.uri,
                                action = link.action,
                                sourceRange = link.sourceRange,
                            )
                        }
                        return null
                    }

                    override fun bindingIdentity(): Any? = this@SwingTerminal.bindingIdentity

                    override fun enterHyperlink(
                        action: SwingHyperlinkAction,
                        row: Int,
                        startColumn: Int,
                        endColumn: Int,
                    ) {
                        val bidi = visualGeometry.bidiLayout.row(renderCache, row)
                        var first = renderCache.columns
                        var last = 0
                        forEachVisualCellSpan(bidi, startColumn, endColumn) { start, end ->
                            first = minOf(first, start)
                            last = maxOf(last, end)
                        }
                        action.mouseEntered(
                            this@SwingTerminal,
                            chrome.left(settings, renderCache.activeBuffer) + first * metrics.cellWidth,
                            floor(
                                chrome.top(settings, renderCache.activeBuffer) + visualGeometry.contentOriginY +
                                    visualGeometry.rowTop(row),
                            ).toInt(),
                            (last - first) * metrics.cellWidth,
                            metrics.cellHeight,
                        )
                    }
                },
            )
        private val searchController: TerminalSearchController =
            TerminalSearchController(
                object : TerminalSearchHost {
                    override val session: TerminalSession? get() = this@SwingTerminal.session
                    override val renderCache: TerminalRenderCache get() = this@SwingTerminal.renderCache

                    override fun scrollToAbsoluteRow(
                        row: Long,
                        center: Boolean,
                    ): Boolean = this@SwingTerminal.scrollToAbsoluteRowOnEdt(row, center)

                    override fun repaint() = this@SwingTerminal.renderFrameController.repaintFrame()
                },
                scope = componentScope,
                analysisDispatcher = searchDispatcher,
            )
        private var shellSuggestionController: SwingShellSuggestionController? = null
        private var automaticSuggestionsSuppressed = false
        private val inputController =
            SwingTerminalInputController(
                object : SwingTerminalInputHost {
                    override val session: TerminalSession? get() = this@SwingTerminal.session

                    override fun updatePointerModifiers(modifiers: Int) {
                        val routingChanged = mouseController.updatePointerModifiers(modifiers)
                        hyperlinkController.updateHyperlinkActivationHover(modifiers and hyperlinkNavigationModifierMask != 0)
                        if (routingChanged) refreshHyperlinkHover()
                    }

                    override fun resetCursorBlink() {
                        if (resetCursorBlinkOnEdt()) renderFrameController.repaintBlinkState()
                    }

                    override fun scrollToLiveViewport() {
                        scrollViewportToOnEdt(0)
                    }

                    override fun setTerminalFocused(focused: Boolean) {
                        this@SwingTerminal.terminalFocused = focused
                        if (!focused) popupCompletionCommand = null
                        if (!focused) clearInlineShellSuggestion()
                        if (settings.inactiveSelectionStyle != null) repaint()
                        if (focused) {
                            suggestionScheduler?.onFocusGained()
                            inlineSuggestionScheduler?.onFocusGained()
                        } else {
                            suggestionScheduler?.onFocusLost()
                            inlineSuggestionScheduler?.onFocusLost()
                        }
                        if (focused) reconcileHyperlinksOnEdt() else clearPointerHover()
                    }

                    override fun repaintCursorState() {
                        renderFrameController.repaintCursorState()
                    }

                    override fun handleHostKeyPressed(event: KeyEvent): Boolean = hostServices.hostKeyHandler.handleKeyPressed(event)

                    override fun handleShellSuggestionKeyPressed(event: KeyEvent): Boolean {
                        val popup = shellSuggestionController
                        val popupPublication = popup?.publication
                        val inlinePublication = inlineRequests.publication
                        val popupAction = popup?.actionFor(event)
                        // Caller keymaps can synchronously replace or republish either surface.
                        if (popupAction != null && popup.publication !== popupPublication) return true
                        if (popupAction != null &&
                            popupAction != SwingShellSuggestionAction.ACCEPT &&
                            popupAction != SwingShellSuggestionAction.ACCEPT_SELECTED
                        ) {
                            val handled = popup.handleAction(popupAction, popupPublication)
                            if (popupAction == SwingShellSuggestionAction.DISMISS) {
                                popupCompletionCommand = null
                                inlineRequests.refreshPresentation()
                            }
                            return handled
                        }
                        val inlineAction = inlineRequests.actionFor(event)
                        if (inlineAction != null && inlineRequests.handleAction(inlineAction, inlinePublication)) return true
                        return popupAction != null && popup.handleAction(popupAction, popupPublication)
                    }

                    override fun invalidateShellSuggestions(textEdit: Boolean) {
                        automaticSuggestionsSuppressed = !textEdit
                        invalidateShellSuggestionsOnEdt(retainPresentation = textEdit)
                    }

                    override fun hideShellSuggestions() {
                        this@SwingTerminal.hideShellSuggestions()
                    }
                },
            )
        private val mouseController =
            SwingTerminalMouseController(
                object : SwingTerminalMouseHost {
                    override val settings: SwingSettings get() = this@SwingTerminal.settings
                    override val metrics: SwingMetrics get() = this@SwingTerminal.metrics
                    override val renderCache: TerminalRenderCache get() = this@SwingTerminal.renderCache
                    override val session: TerminalInputEncoder? get() = this@SwingTerminal.session?.takeUnless { it.isClosed }

                    override fun getInputModeBits(): Long = this@SwingTerminal.session?.takeUnless { it.isClosed }?.getInputModeBits() ?: 0L

                    override fun handleMiddleClickPaste(event: MouseEvent) {
                        handleMiddleClickPasteOnEdt(event)
                    }

                    override fun encodeMouse(event: TerminalMouseEvent) {
                        this@SwingTerminal.session?.encodeMouse(event)
                    }

                    override fun cellAt(
                        x: Int,
                        y: Int,
                        cache: TerminalRenderCache,
                    ): Long = this@SwingTerminal.cellAt(x, y, cache)

                    override fun isTerminalMouseExcludedAt(
                        x: Int,
                        y: Int,
                    ): Boolean = this@SwingTerminal.isPromptDividerAt(x, y) || stickyCommandHeader.contains(x, y)

                    override fun isStickyCommandHeaderAt(
                        x: Int,
                        y: Int,
                    ): Boolean = stickyCommandHeader.contains(x, y)

                    override fun terminalPixelYAt(
                        y: Int,
                        cache: TerminalRenderCache,
                    ): Int = this@SwingTerminal.terminalPixelYAt(y, cache)

                    override fun visibleGridRows(): Int = this@SwingTerminal.visibleGridRows()

                    override fun scrollViewportByPreciseRows(deltaRows: Double): Boolean = viewportController.scrollByPreciseRows(deltaRows)

                    override fun finishViewportScroll() {
                        viewportController.finishScroll()
                    }

                    override fun requestFocusInWindow(): Boolean = this@SwingTerminal.requestFocusInWindow()

                    override fun handlePromptMarkerMousePressed(event: MouseEvent): Boolean =
                        this@SwingTerminal.handlePromptMarkerMousePressed(event)

                    override fun handlePromptMarkerMouseMoved(event: MouseEvent): Boolean =
                        this@SwingTerminal.handlePromptMarkerMouseMoved(event)

                    override fun handlePromptMarkerMouseExited() {
                        this@SwingTerminal.updateHoveredPromptMarker(NO_PROMPT_MARKER_ROW)
                    }

                    override fun handleContextMenuMouseEvent(
                        event: MouseEvent,
                        forcedByShift: Boolean,
                    ): Boolean =
                        this@SwingTerminal.handleContextMenuMouseEvent(
                            event = event,
                            forcedByShift = forcedByShift,
                        )

                    override fun handleHyperlinkMousePressed(event: MouseEvent): Boolean {
                        val handled = hyperlinkController.handleMousePressed(event)
                        if (handled && hyperlinkController.pressedHyperlinkStartsSelectionDrag) {
                            // Direct unmodified links still allow a selection drag; the selection
                            // press arms the drag without overriding modifier-click selection retention.
                            selectionController.handleSelectionMousePressed(event)
                        }
                        return handled
                    }

                    override fun handleHyperlinkMouseReleased(event: MouseEvent): Boolean = hyperlinkController.handleMouseReleased(event)

                    override fun handleHyperlinkMouseDragged() = hyperlinkController.handleMouseDragged()

                    override fun handleHyperlinkMouseMoved(
                        event: MouseEvent,
                        enabled: Boolean,
                    ) {
                        hyperlinkController.handleMouseMoved(event, enabled)
                    }

                    override fun handleHyperlinkMouseExited() {
                        hyperlinkController.handleMouseExited()
                    }

                    override fun clearHyperlinkHover() {
                        clearPointerHover(forgetPointer = false)
                    }

                    override fun handleSelectionMousePressed(event: MouseEvent) {
                        selectionController.handleSelectionMousePressed(event)
                    }

                    override fun handleSelectionMouseReleased(event: MouseEvent) {
                        selectionController.handleSelectionMouseReleased(event)
                    }

                    override fun handleSelectionMouseDragged(event: MouseEvent) {
                        selectionController.handleSelectionMouseDragged(event)
                    }
                },
                chrome,
            )
        private val renderFrameController =
            SwingRenderFrameController(
                object : SwingRenderFrameHost {
                    override val session: TerminalSession? get() = this@SwingTerminal.session
                    override val renderCache: TerminalRenderCache get() = this@SwingTerminal.renderCache
                    override val settings: SwingSettings get() = this@SwingTerminal.settings
                    override val metrics: SwingMetrics get() = this@SwingTerminal.metrics
                    override val visualGeometry: TerminalVisualViewportGeometry
                        get() = this@SwingTerminal.visualGeometry
                    override val searchHighlights get() = this@SwingTerminal.searchController.viewportHighlights
                    override val componentWidth: Int get() = this@SwingTerminal.width
                    override val componentHeight: Int get() = this@SwingTerminal.height
                    override val terminalFocused: Boolean get() = this@SwingTerminal.terminalFocused

                    override fun resetCursorBlinkForFrame(): Boolean = resetCursorBlinkOnEdt()

                    override fun refreshRenderCacheFromSession(session: TerminalSession) {
                        this@SwingTerminal.refreshRenderCacheFromSession(session)
                    }

                    override fun requestRender(session: TerminalSession) {
                        this@SwingTerminal.requestRenderFromSession(session)
                    }

                    override fun clampViewport(
                        historySize: Int,
                        discardedCount: Long,
                    ): Boolean = viewportController.clamp(historySize, discardedCount, settings.scrollOnOutput)

                    override fun requestedViewportOffset(): Int = viewportController.requestedOffset

                    override fun refreshShellIntegrationDecorations(session: TerminalSession): Boolean =
                        this@SwingTerminal.refreshShellIntegrationDecorations(session)

                    override fun refreshSearchForFrame() {
                        this@SwingTerminal.searchController.refreshForFrame()
                    }

                    override fun publishViewportState(historySize: Int) {
                        this@SwingTerminal.publishViewportState(historySize)
                    }

                    override fun repaint() {
                        this@SwingTerminal.repaint()
                    }

                    override fun repaintRegion(
                        x: Int,
                        y: Int,
                        width: Int,
                        height: Int,
                    ) {
                        this@SwingTerminal.repaint(x, y, width, height)
                    }
                },
                chrome,
            )
        internal val cursorTimer =
            Timer(cursorTimerDelay(settings)) {
                cursorBlinkVisible = !cursorBlinkVisible
                renderFrameController.repaintBlinkState()
            }

        private val resizeListener =
            object : ComponentAdapter() {
                override fun componentResized(event: ComponentEvent) {
                    onComponentResizedOnEdt()
                }

                override fun componentShown(event: ComponentEvent) {
                    onComponentShownOnEdt()
                }

                override fun componentHidden(event: ComponentEvent) {
                    onComponentHiddenOnEdt()
                }
            }

        private fun onComponentResizedOnEdt() {
            if (disposed) return
            repaint()
            val boundSession = session
            if (boundSession != null && boundSession.state.value is TerminalSessionState.Closed) {
                // Closed output is retained presentation: refresh its bottom-anchored window
                // for the new bounds without scheduling any transport resize.
                resizeCoalescer.cancelPending()
                resizeCoalescer.cancelRetry()
                requestRenderFromSession(boundSession)
                return
            }
            val target = computeVisibleResizeTargetOnEdt()
            if (target == null) {
                resizeCoalescer.observeAutomatic(null)
                if (initialBindState == InitialBindState.PENDING) {
                    initialBindState = InitialBindState.AWAITING_POSITIVE_SIZE
                    initialBindTarget = null
                }
                return
            }
            when (initialBindState) {
                InitialBindState.AWAITING_POSITIVE_SIZE -> {
                    initialBindState = InitialBindState.PENDING
                    initialBindTarget = target
                    resizeCoalescer.observeInitial(target)
                    submitInitialLatestOnEdt()
                }
                InitialBindState.PENDING -> {
                    initialBindTarget = target
                    resizeCoalescer.observeInitial(target)
                    submitInitialLatestOnEdt()
                }
                else -> resizeCoalescer.observeAutomatic(target)
            }
        }

        private fun onComponentShownOnEdt() {
            if (disposed || session == null) return
            if (!resizeCoalescer.isActive) {
                reattachResizeStateOnEdt()
            } else {
                val target = computeVisibleResizeTargetOnEdt() ?: return
                if (initialBindState == InitialBindState.PENDING ||
                    initialBindState == InitialBindState.AWAITING_POSITIVE_SIZE
                ) {
                    initialBindState = InitialBindState.PENDING
                    initialBindTarget = target
                    resizeCoalescer.observeInitial(target)
                    submitInitialLatestOnEdt()
                } else {
                    resizeCoalescer.observeAutomatic(target)
                }
            }
        }

        private fun onComponentHiddenOnEdt() {
            if (disposed) return
            resizeCoalescer.detach()
            endAltResizeEmptyHoldOnEdt()
        }

        private fun reattachResizeStateOnEdt() {
            if (disposed) return
            val bound = session ?: return
            val binding = bindingIdentity
            if (!binding.get()) return
            val target = computeVisibleResizeTargetOnEdt()
            val actual = readActualSessionGridOnEdt(bound)
            val actualMatches = target != null &&
                actual != null &&
                actual.metadataAvailable &&
                actual.columns == target.columns &&
                actual.rows == target.rows
            resizeCoalescer.attach(binding, target, acknowledgeActualGrid = actualMatches)
            if (target == null) return
            when (initialBindState) {
                InitialBindState.AWAITING_POSITIVE_SIZE, InitialBindState.PENDING -> {
                    initialBindState = InitialBindState.PENDING
                    initialBindTarget = target
                    if (actualMatches) {
                        acknowledgeInitialBindingOnEdt(target)
                    } else {
                        submitInitialLatestOnEdt()
                    }
                }
                InitialBindState.ACKNOWLEDGED -> {
                    if (!actualMatches) resizeCoalescer.observeAutomatic(target)
                }
                InitialBindState.NONE -> {
                    if (actualMatches) {
                        resizeCoalescer.acknowledgeInstalled(target)
                    } else {
                        resizeCoalescer.observeAutomatic(target)
                    }
                }
            }
        }

        private fun clearResizeTrackingOnEdt() {
            resizeCoalescer.cancelPending()
            resizeCoalescer.cancelRetry()
            endAltResizeEmptyHoldOnEdt()
            lastInstalledFrameResizeSequence = 0L
            installedFrameBinding = null
        }

        /**
         * Paints the cached frame directly while its grid still matches the previous size
         * (clipped by the component bounds, bottom-anchored when the height shrank). No
         * bitmap snapshot is involved, so the cropped frame stays crisp like a native editor.
         */
        private fun hyperlinkPresentationContextFor(cache: TerminalRenderCache): RetainableHyperlinkPresentationContext =
            RetainableHyperlinkPresentationContext(
                defaultPresentation = settings.defaultHyperlinkPresentation,
                osc8Presentation = settings.resolvedOsc8HyperlinkPresentation,
                presentations = hyperlinkDiscoveryController.hyperlinkPresentationsFor(cache),
                hyperlinkIds = hyperlinkDiscoveryController.hyperlinkIdsFor(cache),
                followedHyperlinkId = hyperlinkDiscoveryController.followedHyperlinkId,
                hover = hyperlinkController.hover,
            )

        internal fun hyperlinkPresentationContextForTest(
            cache: TerminalRenderCache = renderCache,
        ): RetainableHyperlinkPresentationContext = hyperlinkPresentationContextFor(cache)

        internal val hoveredHyperlinkIdForTest: Int get() = hyperlinkController.hoveredHyperlinkId

        internal fun hasRetainableVisibleContentForTest(
            cache: TerminalRenderCache = renderCache,
        ): Boolean = cache.hasRetainableVisibleContent(hyperlinkPresentationContextFor(cache))

        private fun paintStaleResizeFrame(graphics: Graphics) {
            val hyperlinkContext = hyperlinkPresentationContextFor(renderCache)
            val g = graphics.create() as Graphics2D
            try {
                val gridHeight = renderCache.rows * metrics.cellHeight
                val paintHeight = maxOf(height, gridHeight)
                val dy = (height - paintHeight).toDouble()
                if (dy != 0.0) {
                    // Keep the bottom of the cached frame (input area) visible when shrinking.
                    // The component's own device clip still bounds the visible output.
                    g.translate(0.0, dy)
                }
                painter.paint(
                    g = g,
                    cache = renderCache,
                    settings = settings,
                    metrics = metrics,
                    width = width,
                    height = paintHeight,
                    terminalFocused = terminalFocused,
                    cursorBlinkVisible = cursorBlinkVisible,
                    textBlinkVisible = cursorBlinkVisible,
                    visualGeometry = null,
                    selection = null,
                    searchHighlights = null,
                    shellIntegrationDecorations = null,
                    hoveredPromptMarkerRow = -1,
                    hyperlinkIds = hyperlinkContext.hyperlinkIds ?: renderCache.hyperlinkIds,
                    hyperlinkHover = hyperlinkContext.hover,
                    hyperlinkPresentations = hyperlinkContext.presentations,
                    followedHyperlinkId = hyperlinkContext.followedHyperlinkId,
                    inlineSuggestion = null,
                    inlineForeground = null,
                )
                paintStaleResizeRightRemainder(g, width, paintHeight, renderCache)
            } finally {
                g.dispose()
            }
        }

        internal fun paintStaleResizeRightRemainderForTest(
            graphics: Graphics2D,
            width: Int,
            paintHeight: Int,
            cache: TerminalRenderCache,
        ) = paintStaleResizeRightRemainder(graphics, width, paintHeight, cache)

        /**
         * Continues the cached frame's per-row rightmost cell background into the
         * component area exposed when the component widened before a new frame arrived.
         * The old grid stays untouched; the bottom-right remainder reuses the last
         * visible row's edge background. Runs in the stale frame's translated graphics
         * coordinates so bottom anchoring matches the cached rows.
         */
        private fun paintStaleResizeRightRemainder(
            g: Graphics2D,
            width: Int,
            paintHeight: Int,
            cache: TerminalRenderCache,
        ) {
            val palette = cache.palette
            val buffer = cache.activeBuffer
            val paddingLeft = chrome.left(settings, buffer)
            val paddingTop = chrome.top(settings, buffer)
            val paddingBottom = chrome.bottom(settings, buffer)
            val columns = cache.columns
            val rows = cache.rows
            val cellWidth = metrics.cellWidth
            val cellHeight = metrics.cellHeight
            val gridRight = paddingLeft + maxOf(0, columns) * maxOf(0, cellWidth)
            val stripLeft = maxOf(gridRight, 0)
            if (stripLeft >= width) return
            val stripWidth = width - stripLeft
            val pixels = TerminalDeviceGeometry()
            pixels.update(g)

            fun fillStrip(
                y: Int,
                height: Int,
                argb: Int,
            ) {
                if (stripWidth <= 0 || height <= 0) return
                g.color = Color(argb, true)
                pixels.fillRect(g, stripLeft, y, stripWidth, height)
            }

            val attrWords = cache.attrWords
            val validGrid = cache.hasFrame && columns > 0 && rows > 0 && cellWidth > 0 && cellHeight > 0
            // Start from the palette default so translucent edge colors composite the same
            // way as normal row backgrounds over the painter's clear.
            fillStrip(0, paintHeight, palette.defaultBackground)
            if (!validGrid) return

            fun edgeBackground(row: Int): Int {
                val index = row * columns + (columns - 1)
                if (row !in 0 until rows || index !in attrWords.indices) return palette.defaultBackground
                return SwingColors.background(palette, attrWords[index])
            }

            val gridTop = paddingTop
            val gridClipBottom = maxOf(gridTop, paintHeight - paddingBottom)
            var lastVisibleRowBackground = palette.defaultBackground
            for (row in 0 until rows) {
                val background = edgeBackground(row)
                lastVisibleRowBackground = background
                val rowTop = paddingTop + row * cellHeight
                val visibleTop = maxOf(rowTop, gridTop)
                val visibleBottom = minOf(rowTop + cellHeight, gridClipBottom, paintHeight)
                if (visibleBottom > visibleTop) {
                    fillStrip(visibleTop, visibleBottom - visibleTop, background)
                }
            }
            val gridBottom = paddingTop + rows * cellHeight
            if (gridBottom < paintHeight) {
                fillStrip(gridBottom, paintHeight - gridBottom, lastVisibleRowBackground)
            }
        }

        private var ancestorWindow: Window? = null

        private val windowFocusListener =
            object : WindowAdapter() {
                override fun windowGainedFocus(event: WindowEvent) {
                    reconcileHyperlinksOnEdt()
                    inlineSuggestionScheduler?.onFocusGained()
                }

                override fun windowLostFocus(event: WindowEvent) {
                    clearInlineShellSuggestion()
                    clearPointerHover()
                }
            }

        private val windowStateListener =
            WindowStateListener { event ->
                val iconified = (event.newState and Frame.ICONIFIED) != 0
                updateWindowMinimizedOnEdt(iconified)
            }

        private fun updateMinimizedStateFromAncestor(onComplete: (Throwable?) -> Unit = mutationFailureHandler) {
            val window = ancestorWindow ?: SwingUtilities.getWindowAncestor(this)
            if (window is Frame) {
                val iconified = (window.extendedState and Frame.ICONIFIED) != 0
                updateWindowMinimizedOnEdt(iconified, onComplete)
            } else {
                onComplete(null)
            }
        }

        internal fun updateWindowMinimizedOnEdt(
            minimized: Boolean,
            onComplete: (Throwable?) -> Unit = mutationFailureHandler,
        ) {
            check(SwingUtilities.isEventDispatchThread()) { "Window state must be captured on the EDT" }
            val boundSession = session ?: return
            val binding = bindingIdentity
            sessionMutations.submit(boundSession, binding::get, apply = {
                boundSession.setWindowMinimized(minimized)
                null
            }, complete = onComplete)
        }

        private fun handlePromptMarkerMousePressed(event: MouseEvent): Boolean {
            if (renderCache.activeBuffer == TerminalRenderBufferKind.ALTERNATE) return false
            val row = promptMarkerRowAt(event.x, event.y)
            if (row == NO_PROMPT_MARKER_ROW) return false
            if (!shellIntegrationDecorations.isPromptMarkerInteractiveAt(row)) {
                event.consume()
                return true
            }
            if (!SwingUtilities.isLeftMouseButton(event)) return false
            val recordId = shellIntegrationDecorations.commandRecordIdAt(row)
            if (recordId == TerminalShellIntegrationCommandRecord.NONE) return false
            if (!commandInteractionController.selectCommandBlock(recordId)) return false
            event.consume()
            return true
        }

        private fun handlePromptMarkerMouseMoved(event: MouseEvent): Boolean {
            if (renderCache.activeBuffer == TerminalRenderBufferKind.ALTERNATE) {
                updateHoveredPromptMarker(NO_PROMPT_MARKER_ROW)
                return false
            }
            val row = promptMarkerRowAt(event.x, event.y)
            updateHoveredPromptMarker(row)
            if (row != NO_PROMPT_MARKER_ROW) hyperlinkController.clearHyperlinkHover()
            return row != NO_PROMPT_MARKER_ROW
        }

        private fun promptMarkerRowAt(
            x: Int,
            y: Int,
        ): Int {
            val paddingLeft = chrome.left(settings, renderCache.activeBuffer)
            if (settings.promptDecoration == SwingPromptDecoration.DIVIDER) {
                val right = width - chrome.right(settings, renderCache.activeBuffer)
                if (x !in 0 until right) return NO_PROMPT_MARKER_ROW
                return visualGeometry.dividerRowAtComponentY(y, chrome.top(settings, renderCache.activeBuffer))
            }
            val gutterWidth = chrome.promptDecorationGutterWidth(settings, renderCache.activeBuffer)
            if (gutterWidth <= 0 || x !in (paddingLeft - gutterWidth) until paddingLeft) {
                return NO_PROMPT_MARKER_ROW
            }
            val row = cellAt(x, y, renderCache).toInt()
            return if (shellIntegrationDecorations.hasPromptStartAt(row)) row else NO_PROMPT_MARKER_ROW
        }

        private fun isPromptDividerAt(
            x: Int,
            y: Int,
        ): Boolean = settings.promptDecoration == SwingPromptDecoration.DIVIDER && promptMarkerRowAt(x, y) != NO_PROMPT_MARKER_ROW

        private fun updateHoveredPromptMarker(row: Int) {
            val hoveredRow = if (shellIntegrationDecorations.isPromptMarkerInteractiveAt(row)) row else NO_PROMPT_MARKER_ROW
            if (hoveredPromptMarkerRow != hoveredRow) {
                hoveredPromptMarkerRow = hoveredRow
                repaint()
            }
            updatePointerCursor()
        }

        private fun clearPointerHover(forgetPointer: Boolean = true) {
            if (forgetPointer) stickyCommandHeader.clearHover()
            if (forgetPointer) mouseController.updatePointerModifiers(0)
            updateHoveredPromptMarker(NO_PROMPT_MARKER_ROW)
            hyperlinkController.clearHyperlinkHover(forgetPointer)
        }

        private fun refreshHyperlinkHover() {
            stickyCommandHeader.refreshPointer()
            if (stickyCommandHeader.hovered || mouseController.isMouseTrackingIntercepted()) {
                hyperlinkController.clearHyperlinkHover(forgetPointer = false)
            } else {
                hyperlinkController.refreshHyperlinkHover()
            }
            updatePointerCursor()
        }

        private fun updatePointerCursor() {
            val shape = session?.pointerShape
            val next =
                when {
                    stickyCommandHeader.hovered -> HAND_CURSOR
                    hoveredPromptMarkerRow != NO_PROMPT_MARKER_ROW -> HAND_CURSOR
                    hyperlinkCursor === HAND_CURSOR -> HAND_CURSOR
                    shape != null -> APPLICATION_POINTER_CURSORS[shape.ordinal]
                    else -> hyperlinkCursor
                }
            if (cursor !== next) cursor = next
        }

        init {
            font = settings.font
            background = Color(settings.palette.defaultBackground, true)
            foreground = Color(settings.palette.defaultForeground, true)
            isOpaque = true
            isFocusable = true
            focusTraversalKeysEnabled = false
            addFocusListener(inputController.focusListener)
            selectionController.addListener { _, current ->
                terminalAccessibility?.invalidate()
                if (current != null) clearInlineShellSuggestion()
                updateInlineSuggestionEligibilityOnEdt()
            }
            addKeyListener(inputController.keyListener)
            addInputMethodListener(
                object : InputMethodListener {
                    override fun inputMethodTextChanged(event: InputMethodEvent) {
                        KetraTermImeSupport.handle(this, event)
                        inputController.discardTypedKeyIdentity()
                        val text = event.text
                        inlineCompositionActive = text != null && text.endIndex - text.beginIndex > event.committedCharacterCount
                        if (inlineCompositionActive) {
                            automaticSuggestionsSuppressed = true
                            cancelAndHideShellSuggestionsOnEdt("Input composition started")
                        }
                        clearInlineShellSuggestion()
                        updateInlineSuggestionEligibilityOnEdt()
                    }

                    override fun caretPositionChanged(event: InputMethodEvent) = Unit
                },
            )
            addMouseListener(terminalMouseListener)
            addMouseMotionListener(terminalMouseMotionListener)
            addMouseWheelListener(mouseController.wheelListener)
            addComponentListener(resizeListener)
            addPropertyChangeListener("graphicsConfiguration") {
                updateVisualViewportGeometry()
                repaint()
            }
            addHierarchyListener { event ->
                if (event.changeFlags and HierarchyEvent.SHOWING_CHANGED.toLong() != 0L) {
                    if (isShowing) reconcileHyperlinksOnEdt() else clearPointerHover()
                }
            }
            preferredSize = preferredGridSize(settings.columns, settings.rows)
            cursorTimer.isRepeats = true
            configureCursorTimerOnEdt()
            configureVisualBellOnEdt()
        }

        /**
         * Binds rendering and input to the host-owned [session].
         *
         * Binding applies the current ambiguous-width policy, palette, cursor shape,
         * and paste policy to the session. Positive component bounds also resize
         * its grid and connector. Scrolling controls the session's single published
         * viewport. Prior session settings are not restored when unbinding.
         *
         * Rebinding cancels the previous view's observation and pending mutations;
         * it does not close either session. View binding takes effect on the EDT;
         * captured session settings and geometry are applied in order on a worker.
         * Calls from other threads dispatch asynchronously to the EDT.
         *
         * @param session terminal session to display.
         * @param onComplete receives `null` after initial session settings and geometry
         * have applied, or their failure. Runs once on the EDT; rebinding or disposal
         * before admission reports [CancellationException]. Queue rejection is also reported here.
         * A setup failure removes the partial binding. Applied session settings are not restored.
         */
        @JvmOverloads
        public fun bind(
            session: TerminalSession,
            onComplete: (Throwable?) -> Unit = mutationFailureHandler,
        ) {
            runOnEdt(
                Runnable {
                    if (disposed) {
                        onComplete(CancellationException("Terminal view disposed"))
                        return@Runnable
                    }
                    bindOnEdt(session, onComplete)
                },
            )
        }

        /**
         * Removes the current session binding.
         *
         * Cancels view observation and suggestion work without closing the session
         * or restoring its previous settings. Calls on the EDT take effect immediately;
         * calls from other threads dispatch asynchronously to the EDT.
         * Cleanup completes before a callback failure or cancellation propagates on
         * the EDT; later cleanup failures are suppressed on the first failure.
         */
        public fun unbind() {
            runOnEdt(unbindRunnable)
        }

        /**
         * Permanently releases UI-side resources owned by this terminal component.
         *
         * Hosts should call this when a terminal tab is closed. The bound session,
         * if any, is unbound but remains host-owned. A disposed component must not
         * be rebound to another session. Calls on the EDT take effect immediately;
         * calls from other threads dispatch asynchronously to the EDT.
         * Every owned cleanup is attempted before a failure or cancellation propagates
         * on the EDT; later cleanup failures are suppressed on the first failure.
         */
        public fun dispose() {
            runOnEdt {
                disposeOnEdt()
            }
        }

        /** Applies changed settings and logs operational failures. See [reloadSettings] with a completion callback. */
        public fun reloadSettings() {
            reloadSettings(mutationFailureHandler)
        }

        /**
         * Applies changed settings, rebuilding geometry only when its inputs change.
         *
         * Calls from other threads dispatch asynchronously to the EDT. View settings
         * take effect there; captured session settings and geometry run on an ordered worker.
         * Unchanged host palette and cursor settings preserve application-controlled values.
         * Retry after a failure to apply the remaining changes. Applied changes are not rolled back.
         *
         * [onComplete] runs once on the EDT after setup and accepted session work finish.
         * It receives null on success, or the setup, queue admission, or application failure.
         * Rebinding, disposal, and superseded geometry report [CancellationException].
         * An unbound view applies presentation settings only. Completion does not cover later component events.
         */
        public fun reloadSettings(onComplete: (Throwable?) -> Unit) {
            runOnEdt { reloadSettingsOnEdt(onComplete) }
        }

        /**
         * Applies [policy] after previously accepted view settings and geometry changes.
         *
         * Call on the EDT. Session admission runs on a worker. [onComplete] runs on
         * the EDT after application, with `null` on success or the failure otherwise.
         * Rebinding, disposal, or session closure cancels obsolete work and reports
         * [CancellationException]. The default completion logs operational failures.
         *
         * @param policy immutable host security policy to apply to the bound session.
         * @param onComplete completion callback, invoked once for an accepted request.
         * @throws IllegalStateException if called off the EDT, no session is bound,
         * or the bounded mutation queue is full.
         */
        @JvmOverloads
        public fun setHostPolicy(
            policy: HostPolicy,
            onComplete: (Throwable?) -> Unit = mutationFailureHandler,
        ) {
            check(SwingUtilities.isEventDispatchThread()) { "Host policy must be captured on the EDT" }
            val boundSession = checkNotNull(session) { "No terminal session is bound" }
            val binding = bindingIdentity
            sessionMutations.submit(boundSession, binding::get, apply = {
                boundSession.setHostPolicy(policy)
                null
            }, complete = onComplete)
        }

        /**
         * Schedules the current visible cell and pixel dimensions for the bound session.
         *
         * Call on the EDT after laying out the component. This also reconciles an
         * externally resized grid even when the component bounds did not change.
         * Geometry admission shares the ordered settings worker; newer geometry
         * may supersede this request. [onComplete] runs on the EDT after installation.
         * Success confirms that its cell and pixel geometry is still current and
         * no later geometry request is pending. An admitted resize still installs
         * its viewport anchor before reporting that its completion became obsolete.
         *
         * @param onComplete receives `null` on completion or an operational failure;
         * superseded, unbound, closed, or disposed requests report [CancellationException].
         * @throws IllegalStateException if called off the EDT or the bounded queue is full.
         */
        @JvmOverloads
        public fun resizeSessionToVisibleGrid(onComplete: (Throwable?) -> Unit = mutationFailureHandler) {
            check(SwingUtilities.isEventDispatchThread()) { "Viewport geometry must be captured on the EDT" }
            requestGeometryNowOnEdt(
                force = true,
                publishWhenUnchanged = true,
                propagateRejection = true,
                onComplete = onComplete,
            )
        }

        /**
         * Triggers this component's visual bell indicator.
         *
         * Hosts should call this when the bound terminal session emits BEL and
         * the current host settings allow visual bell presentation. The method
         * may be called from any thread; animation state is updated on the EDT.
         */
        public fun showVisualBell() {
            runOnEdt {
                visualBellController.trigger()
            }
        }

        /**
         * Returns the session grid size for this component's current bounds.
         * Narrow bounds retain at least two columns and one row; painting clips to the component.
         *
         * This method may be called from any thread. EDT callers refresh the
         * snapshot from live component state before reading it; off-EDT callers read
         * the last EDT-published snapshot without blocking the event queue.
         *
         * @return dimension where width is columns and height is rows.
         */
        public fun visibleGridSize(): Dimension {
            if (!SwingUtilities.isEventDispatchThread()) return viewportController.visibleGridSizeSnapshot()
            return viewportController.visibleGridSizeOnEdt(
                settings,
                metrics,
                width,
                height,
                renderCache.activeBuffer,
            )
        }

        /**
         * Returns the latest presentation scrollback viewport snapshot.
         *
         * This method may be called from any thread. EDT callers refresh the
         * snapshot from live component and render-cache state before reading it;
         * off-EDT callers copy one complete EDT publication under the short monitor
         * shared with publication, without dispatching to the EDT.
         *
         * @return current scrollback viewport state.
         */
        public fun viewportState(): TerminalViewportState {
            if (SwingUtilities.isEventDispatchThread()) {
                publishViewportState(renderCache.historySize, notifyListener = false)
            }
            return viewportController.viewportStateSnapshot()
        }

        /**
         * Returns to the live terminal viewport.
         *
         * This method may be called from any thread; component state is updated
         * asynchronously on the EDT.
         */
        public fun scrollToLiveViewport() {
            scrollToScrollbackOffset(0)
        }

        /**
         * Scrolls to an absolute scrollback offset.
         *
         * The offset uses terminal-native coordinates: `0` is live output and
         * larger values move farther back into scrollback history. Values beyond
         * available history are clamped on the EDT.
         *
         * @param scrollbackOffset requested whole-row offset from live output.
         */
        public fun scrollToScrollbackOffset(scrollbackOffset: Int) {
            runOnEdt {
                scrollViewportToOnEdt(scrollbackOffset)
            }
        }

        /**
         * Applies a signed scrollback delta in presentation slots.
         *
         * Positive values move farther back into scrollback; negative values move
         * toward the live viewport. Fractional values accumulate until they
         * produce a whole-row destination. With [SwingSettings.smoothScrolling] enabled,
         * animation may render between rows but completes on the destination row;
         * otherwise each destination applies immediately.
         *
         * Divider mode counts a prompt band as one slot, alongside text rows.
         * @param deltaLines signed slot delta.
         */
        public fun scrollViewportBy(deltaLines: Double) {
            require(deltaLines.isFinite()) { "deltaLines must be finite, was $deltaLines" }
            runOnEdt {
                viewportController.scrollByPreciseRows(deltaLines)
            }
        }

        override fun scrollFromScrollbar(
            scrollbackOffset: Int,
            valueIsAdjusting: Boolean,
        ) {
            require(scrollbackOffset >= 0) { "scrollbackOffset must be >= 0, was $scrollbackOffset" }
            if (SwingUtilities.isEventDispatchThread()) {
                scrollFromScrollbarOnEdt(scrollbackOffset, valueIsAdjusting)
                return
            }
            runOnEdt {
                scrollFromScrollbarOnEdt(scrollbackOffset, valueIsAdjusting)
            }
        }

        private fun scrollFromScrollbarOnEdt(
            scrollbackOffset: Int,
            valueIsAdjusting: Boolean,
        ) {
            if (valueIsAdjusting) {
                viewportController.jumpToRow(scrollbackOffset)
            } else {
                viewportController.scrollToRow(scrollbackOffset)
            }
        }

        /**
         * Scrolls to the nearest previous shell command.
         *
         * The component uses the selected integration's command metadata and reveals
         * the command's prompt-start line when present, otherwise its command
         * start line. When that line is already the navigation anchor, it reveals
         * the preceding command. This method may be called from any thread; component state
         * is updated asynchronously on the EDT.
         */
        public fun scrollToPreviousCommand() {
            runOnEdt {
                commandInteractionController.scrollToCommand(previous = true)
            }
        }

        /**
         * Scrolls to the nearest next shell command.
         *
         * The component uses the selected integration's command metadata and reveals
         * the command's prompt-start line when present, otherwise its command
         * start line. This method may be called from any thread; component state
         * is updated asynchronously on the EDT.
         */
        public fun scrollToNextCommand() {
            runOnEdt {
                commandInteractionController.scrollToCommand(previous = false)
            }
        }

        /**
         * Returns the command record at component coordinates [x], [y].
         *
         * Prompt-only rows and rows without command metadata return
         * [TerminalShellIntegrationCommandRecord.NONE]. This method is intended
         * for Swing event handlers and returns `0` when called off the EDT.
         *
         * @param x component x coordinate in pixels.
         * @param y component y coordinate in pixels.
         * @return command record id at the coordinate, or `0`.
         */
        public fun commandRecordAt(
            x: Int,
            y: Int,
        ): Int {
            if (!SwingUtilities.isEventDispatchThread()) return TerminalShellIntegrationCommandRecord.NONE
            return commandInteractionController.commandRecordAt(x, y)
        }

        /**
         * Selects command output for the command under component coordinates [x], [y].
         *
         * The selection covers command output only, excluding prompt/input rows
         * for command records whose start marker was exclusive. This method is
         * intended for Swing event handlers and returns `false` off the EDT.
         *
         * @param x component x coordinate in pixels.
         * @param y component y coordinate in pixels.
         * @return true when command output was selected.
         */
        public fun selectCommandOutputAt(
            x: Int,
            y: Int,
        ): Boolean = SwingUtilities.isEventDispatchThread() && commandInteractionController.selectCommandOutputAt(x, y)

        /**
         * Selects command output for [recordId].
         *
         * The selection covers command output only, excluding prompt/input rows
         * for command records whose start marker was exclusive. This method is
         * intended for Swing event handlers and returns `false` off the EDT.
         *
         * @param recordId retained command record id.
         * @return true when command output was selected.
         */
        public fun selectCommandOutput(recordId: Int): Boolean =
            SwingUtilities.isEventDispatchThread() && commandInteractionController.selectCommandOutput(recordId)

        /**
         * Returns all currently retained output for [recordId].
         *
         * Soft-wrapped rows are joined while hard row boundaries become
         * newlines. This synchronous EDT-only query may allocate in proportion to
         * the retained output. Prefer [commandOutputTextAsync] for UI workflows.
         *
         * @param recordId retained command record id.
         * @return command output, or `null` when unavailable or called off the EDT.
         */
        public fun commandOutputText(recordId: Int): String? {
            if (!SwingUtilities.isEventDispatchThread()) return null
            return commandInteractionController.commandOutputText(recordId)
        }

        /**
         * Reads retained command output off the EDT. May be called from any coroutine.
         * Returns null when unavailable, changed during extraction, or the binding was replaced.
         * Caller cancellation or an ended binding stops extraction between bounded batches.
         * Cancellation and failures propagate to the caller.
         */
        public suspend fun commandOutputTextAsync(recordId: Int): String? =
            withContext(uiCoroutineDispatcher) {
                if (disposed || session == null) return@withContext null
                val read = commandInteractionController.captureTextRead(recordId) ?: return@withContext null
                extractText(read)
            }

        /**
         * Copies all retained output for [recordId] through the host clipboard service.
         *
         * @param recordId retained command record id.
         * Extraction runs on a worker; the clipboard's suspend operation starts on the EDT and
         * the system service performs native access on a worker. A newer copy request
         * supersedes an unfinished copy. Unbinding or disposal cancels pending work;
         * a native write already entered cannot be undone.
         * @return `true` when the request was accepted; `false` when unavailable or called off the EDT.
         */
        public fun copyCommandOutputToClipboard(recordId: Int): Boolean {
            if (!SwingUtilities.isEventDispatchThread() || disposed || session == null) return false
            val read = commandInteractionController.captureTextRead(recordId) ?: return false
            startCopy { extractText(read) }
            return true
        }

        /**
         * Copies captured command text for [recordId] through the host clipboard service.
         *
         * @param recordId retained command record id.
         * @return `true` when a copy request was accepted; `false` when unavailable or called off the EDT.
         */
        public fun copyCommandTextToClipboard(recordId: Int): Boolean {
            if (!SwingUtilities.isEventDispatchThread()) return false
            val text = session?.shellIntegrationState?.commandText(recordId) ?: return false
            return copyTextToClipboard(text)
        }

        override fun addNotify() {
            enableInputMethods(true)
            super.addNotify()
            if (disposed) return
            terminalFocused = isFocusOwner
            configureCursorTimerOnEdt()

            val window = SwingUtilities.getWindowAncestor(this)
            if (window != null) {
                ancestorWindow = window
                window.addWindowStateListener(windowStateListener)
                window.addWindowFocusListener(windowFocusListener)
                updateMinimizedStateFromAncestor()
            }
            reconcileHyperlinksOnEdt()
            if (session != null) reattachResizeStateOnEdt()
        }

        override fun removeNotify() {
            terminalFocused = false
            cleanupSwingResources(
                ::clearInlineShellSuggestion,
                KetraTermImeSupport::resetComposing,
                ::onComponentHiddenOnEdt,
                cursorTimer::stop,
                visualBellController::stop,
                viewportController::finishScroll,
                selectionController::stopSelectionDrag,
                mouseController::resetInput,
                { clearPointerHover() },
                ::detachAncestorWindow,
                { super.removeNotify() },
            )
        }

        override fun doLayout() {
            super.doLayout()
            layoutShellSuggestionPopup()
        }

        private fun layoutShellSuggestionPopup() {
            val controller = shellSuggestionController ?: return
            val popup = controller.popup
            val state = controller.state()
            if (!state.visible) {
                popup.setBounds(0, 0, 0, 0)
                return
            }

            val preferred = popup.preferredSize
            val activeBuffer = renderCache.activeBuffer
            val paddingLeft = chrome.left(settings, activeBuffer)
            val paddingRight = chrome.right(settings, activeBuffer)
            val paddingTop = chrome.top(settings, activeBuffer)
            val availableWidth = width - paddingLeft - paddingRight
            val popupWidth = minOf(availableWidth, preferred.width).coerceAtLeast(0)
            val paddingBottom = chrome.bottom(settings, activeBuffer)
            val availableHeight = (height - paddingTop - paddingBottom).coerceAtLeast(0)
            if (popupWidth == 0 || availableHeight == 0 || preferred.height <= 0) {
                popup.setBounds(0, 0, 0, 0)
                return
            }

            val contentOriginY = if (visualGeometry.rowCount == renderCache.rows) visualGeometry.contentOriginY else 0.0
            val anchorColumn =
                if (state.anchorColumn in 0 until renderCache.columns) {
                    visualGeometry.bidiLayout.row(renderCache, state.anchorRow)?.visualColumn(state.anchorColumn) ?: state.anchorColumn
                } else {
                    state.anchorColumn
                }
            val hasCellBounds = copyCellBounds(state.anchorColumn, state.anchorRow, suggestionAnchorBounds)
            // Explicit host context also works without a frame; keep its grid-coordinate fallback.
            val anchorX =
                if (hasCellBounds) {
                    suggestionAnchorBounds.x
                } else {
                    (paddingLeft.toLong() + anchorColumn.toLong() * metrics.cellWidth)
                        .coerceIn(Int.MIN_VALUE.toLong(), Int.MAX_VALUE.toLong())
                        .toInt()
                }
            val bottomLimit = height - paddingBottom
            val fallbackRowTop =
                if (visualGeometry.rowCount > 0) {
                    visualGeometry.rowTop(state.anchorRow).toDouble()
                } else {
                    state.anchorRow.toDouble() * metrics.cellHeight
                }
            val anchorTop =
                if (hasCellBounds) {
                    suggestionAnchorBounds.y
                } else {
                    floor(paddingTop + contentOriginY + fallbackRowTop).toInt().coerceIn(paddingTop, bottomLimit)
                }
            val anchorBottom =
                if (hasCellBounds) {
                    suggestionAnchorBounds.y + suggestionAnchorBounds.height
                } else {
                    ceil(paddingTop + contentOriginY + fallbackRowTop + metrics.cellHeight).toInt().coerceIn(paddingTop, bottomLimit)
                }
            val spaceAbove = anchorTop - paddingTop
            val spaceBelow = bottomLimit - anchorBottom
            val placeBelow = preferred.height <= spaceBelow || spaceBelow >= spaceAbove
            val popupHeight = minOf(preferred.height, if (placeBelow) spaceBelow else spaceAbove)
            val popupY = if (placeBelow) anchorBottom else anchorTop - popupHeight
            val popupX = anchorX.coerceIn(paddingLeft, maxOf(paddingLeft, width - paddingRight - popupWidth))
            popup.setBounds(popupX, popupY, popupWidth, popupHeight)
        }

        /**
         * Presents a literal append-only ghost suffix against a previously captured edit context.
         * Call on the EDT after asynchronous provider work. Returns false and clears the previous
         * preview for stale, unconfirmed, unsupported or obstructed input. Text is single-line,
         * control-free UTF-16, bounded to 16,384 code units. Wrapping clips to free visible cells;
         * the live grid, selection and copied output never include the preview. [foreground] is an
         * optional ARGB color; otherwise the current terminal foreground is used, at muted opacity.
         * This rendering API installs no provider or acceptance bindings and does not own [expected].
         * A newer request started by a close callback takes precedence over this presentation.
         */
        @JvmOverloads
        @ExperimentalShellSuggestionsApi
        public fun presentInlineShellSuggestion(
            expected: TerminalCommandEditContext,
            ghostText: String,
            foreground: Int? = null,
        ): Boolean {
            check(SwingUtilities.isEventDispatchThread()) { "inline presentation must run on the EDT" }
            val revision = inlineRequests.revision + 1
            inlineRequests.close()
            if (inlineRequests.revision != revision) return false
            val presented = presentInlineShellSuggestionRendering(expected, ghostText, foreground)
            if (presented) inlineSuggestionScheduler?.onExplicitRequest()
            return presented
        }

        private fun presentInlineShellSuggestionRendering(
            expected: TerminalCommandEditContext,
            ghostText: String,
            foreground: Int?,
        ): Boolean {
            check(SwingUtilities.isEventDispatchThread()) { "inline presentation must run on the EDT" }
            clearInlineShellSuggestionRendering(notify = false)
            try {
                val bound = session ?: return false
                if (disposed ||
                    !bindingIdentity.get() ||
                    !terminalFocused ||
                    ancestorWindow?.isFocused == false ||
                    inlineCompositionActive ||
                    !isLiveViewportOnEdt() ||
                    selectionController.currentRange() != null
                ) {
                    return false
                }
                val cells = bound.captureCommandSuffixPreview(expected, ghostText) ?: return false
                refreshRenderCacheFromSession(bound, live = sharedSuggestionPopupEnabled != null)
                val inline = InlineShellSuggestion(bound, expected, cells, foreground)
                if (!bound.isCommandEditCurrent(expected) || !inline.reconcile(renderCache)) return false
                inlineShellSuggestion = inline
                inlineObservationJob =
                    componentScope.launch {
                        bound.commandEditChanges.collect {
                            if (inlineShellSuggestion === inline) {
                                if (!bound.isCommandEditCurrent(expected) || !inline.reconcile(renderCache)) clearInlineShellSuggestion()
                                repaint()
                            }
                        }
                    }
                repaint()
                return true
            } finally {
                inlineSuggestionPresentation.value = if (inlineShellSuggestion != null) inlineRequests.publication else null
            }
        }

        /**
         * Closes managed inline work and removes its presentation on the EDT. A token passed to
         * the low-level rendering overload remains caller-owned and is not cancelled.
         */
        @ExperimentalShellSuggestionsApi
        public fun clearInlineShellSuggestion() {
            check(SwingUtilities.isEventDispatchThread()) { "inline presentation must run on the EDT" }
            inlineRequests.close()
        }

        private fun clearInlineShellSuggestionRendering(notify: Boolean = true) {
            inlineObservationJob?.cancel()
            inlineObservationJob = null
            if (notify) inlineSuggestionPresentation.value = null
            if (inlineShellSuggestion == null) return
            inlineShellSuggestion = null
            repaint()
        }

        /** Captures an independent session-backed inline interaction on the EDT, before provider work. */
        @JvmOverloads
        @ExperimentalShellSuggestionsApi
        public fun beginInlineShellSuggestionInteraction(
            feedbackHandler: SwingShellSuggestionFeedbackHandler = SwingShellSuggestionFeedbackHandler.NONE,
        ): SwingShellSuggestionInteraction? {
            check(SwingUtilities.isEventDispatchThread()) { "inline requests must run on the EDT" }
            return inlineRequests.begin(feedbackHandler)?.also { inlineSuggestionScheduler?.onExplicitRequest() }
        }

        /**
         * Installs a host-owned inline provider for optional automatic and explicit requests.
         * Call on the EDT before or after binding. Replacement cancels automatic inline work;
         * manual interactions remain caller-owned. Providers survive rebinding and are never closed here.
         */
        @ExperimentalShellSuggestionsApi
        public fun setInlineShellSuggestionProvider(provider: SwingInlineShellSuggestionProvider?) {
            check(SwingUtilities.isEventDispatchThread()) { "inline providers must be configured on the EDT" }
            if (disposed) return
            if (provider != null && sharedSuggestionPopupEnabled != null) {
                setShellSuggestionProviderOnEdt(shellSuggestionProvider, sharedPopupEnabled = null)
            }
            if (inlineShellSuggestionProvider !== provider) {
                inlineShellSuggestionProvider = provider
                inlineSuggestionScheduler?.stop()
                if (inlineRequests.isAutomatic) inlineRequests.close()
            }
            reconcileInlineSuggestionSchedulerOnEdt()
        }

        /**
         * Explicitly requests the configured inline provider, even when automatic inline requests are disabled.
         * Call on the EDT. Returns the caller-owned interaction, or null when no provider or editable context is available.
         */
        @JvmOverloads
        @ExperimentalShellSuggestionsApi
        public fun requestActiveInlineShellSuggestions(
            feedbackHandler: SwingShellSuggestionFeedbackHandler = SwingShellSuggestionFeedbackHandler.NONE,
        ): SwingShellSuggestionInteraction? {
            check(SwingUtilities.isEventDispatchThread()) { "inline requests must run on the EDT" }
            val provider = inlineShellSuggestionProvider ?: return null
            val interaction = beginInlineShellSuggestionInteraction(feedbackHandler) ?: return null
            requestInlineShellSuggestions(interaction, provider)
            return interaction
        }

        /** Opens one inline provider on the EDT and collects its source off the EDT. Popup requests remain independent. */
        @ExperimentalShellSuggestionsApi
        public fun requestInlineShellSuggestions(
            interaction: SwingShellSuggestionInteraction,
            provider: SwingInlineShellSuggestionProvider,
        ) {
            check(SwingUtilities.isEventDispatchThread()) { "inline requests must run on the EDT" }
            inlineRequests.request(interaction, provider)
        }

        /** Attempts the entire currently visible inline edit once, using its original captured authority. */
        @ExperimentalShellSuggestionsApi
        public fun acceptInlineShellSuggestion(): SwingShellSuggestionAcceptanceResult {
            check(SwingUtilities.isEventDispatchThread()) { "inline acceptance must run on the EDT" }
            return inlineRequests.accept()
        }

        /**
         * Accepts leading whitespace and the next non-whitespace run of the visible inline suffix.
         * Paths stay together; spaces split quoted arguments too. Grapheme clusters stay intact.
         * The remainder is hidden until the shell reports the accepted prefix without intervening
         * input, resize, or shell metadata changes. Runs on the EDT; unbound in the default keymap.
         */
        @ExperimentalShellSuggestionsApi
        public fun acceptInlineShellSuggestionNextWord(): SwingShellSuggestionAcceptanceResult {
            check(SwingUtilities.isEventDispatchThread()) { "inline acceptance must run on the EDT" }
            return inlineRequests.acceptNextWord()
        }

        /** Explicitly dismisses the visible inline publication and reports its preference feedback. */
        @ExperimentalShellSuggestionsApi
        public fun dismissInlineShellSuggestion(): Boolean {
            check(SwingUtilities.isEventDispatchThread()) { "inline dismissal must run on the EDT" }
            return inlineRequests.dismiss()
        }

        /**
         * Replaces inline Right/Escape defaults. Inline acceptance wins while the popup is
         * passive; deliberate popup browsing hides inline text and owns its acceptance keys.
         */
        @ExperimentalShellSuggestionsApi
        public fun setInlineShellSuggestionKeymap(keymap: SwingShellSuggestionKeymap) {
            check(SwingUtilities.isEventDispatchThread()) { "inline keymap must run on the EDT" }
            inlineRequests.keymap = keymap
        }

        /** Replaces popup bindings on the EDT. Selected-only actions still require deliberate selection. */
        @ExperimentalShellSuggestionsApi
        public fun setShellSuggestionKeymap(keymap: SwingShellSuggestionKeymap) {
            check(SwingUtilities.isEventDispatchThread()) { "popup keymap must run on the EDT" }
            suggestionKeymap = keymap
        }

        override fun setBounds(
            x: Int,
            y: Int,
            width: Int,
            height: Int,
        ) {
            super.setBounds(x, y, width, height)
        }

        private fun shouldPaintStaleAltResizeFrameOnEdt(): Boolean {
            val cache = renderCache
            if (!cache.hasFrame || cache.activeBuffer != TerminalRenderBufferKind.ALTERNATE) return false
            if (!cache.hasRetainableVisibleContent(hyperlinkPresentationContextFor(cache))) return false
            if (altResizeStaleHold) return true
            val target = computeVisibleResizeTargetOnEdt() ?: return false
            val frameColumns = if (cache.terminalColumns > 0) cache.terminalColumns else cache.columns
            val frameRows = if (cache.terminalRows > 0) cache.terminalRows else cache.rows
            return frameColumns != target.columns || frameRows != target.rows
        }

        override fun paintComponent(graphics: Graphics) {
            super.paintComponent(graphics)
            if (shouldPaintStaleAltResizeFrameOnEdt()) {
                paintStaleResizeFrame(graphics)
                return
            }
            paintTerminalContent(graphics)
        }

        private fun paintTerminalContent(graphics: Graphics) {
            val inline =
                inlineShellSuggestion?.takeIf {
                    val valid =
                        !disposed &&
                            terminalFocused &&
                            ancestorWindow?.isFocused != false &&
                            session === it.session &&
                            isLiveViewportOnEdt() &&
                            selectionController.currentRange() == null &&
                            it.reconcile(renderCache)
                    if (!valid) {
                        clearInlineShellSuggestionRendering()
                        val expected = it.expected
                        SwingUtilities.invokeLater {
                            inlineRequests.invalidate(expected)
                        }
                    }
                    valid
                }

            val g = graphics.create() as Graphics2D
            try {
                if (!renderCache.hasFrame) {
                    painter.clear(g, settings.palette, width, height)
                    visualBellController.paint(g, width, height)
                    return
                }

                painter.paint(
                    g = g,
                    cache = renderCache,
                    settings = settings,
                    metrics = metrics,
                    width = width,
                    height = height,
                    terminalFocused = terminalFocused,
                    cursorBlinkVisible = cursorBlinkVisible,
                    textBlinkVisible = cursorBlinkVisible,
                    visualGeometry = visualGeometry,
                    selection = selectionController.getViewportSelection(renderCache),
                    searchHighlights = searchController.viewportHighlights,
                    shellIntegrationDecorations = shellIntegrationDecorations,
                    hoveredPromptMarkerRow = hoveredPromptMarkerRow,
                    hyperlinkIds = hyperlinkDiscoveryController.hyperlinkIdsFor(renderCache),
                    hyperlinkHover = hyperlinkController.hover,
                    hyperlinkPresentations = hyperlinkDiscoveryController.hyperlinkPresentationsFor(renderCache),
                    followedHyperlinkId = hyperlinkDiscoveryController.followedHyperlinkId,
                    inlineSuggestion = inline?.cells,
                    inlineForeground = inline?.foreground,
                )
                stickyCommandHeader.paint(g)
                if (hostServices.scrollbarOverlayEnabled) {
                    scrollbarOverlay.paint(
                        g = g,
                        settings = settings,
                        activeBuffer = renderCache.activeBuffer,
                        palette = renderCache.palette,
                        componentWidth = width,
                        componentHeight = height,
                        historySize = viewportController.historySize,
                        visualScrollOffsetPixels = viewportController.visualScrollOffsetPixels,
                        visualScrollRangePixels = viewportController.visualScrollRangePixels,
                        viewportHeightPixels = viewportController.viewportHeightPixels,
                    )
                }
                visualBellController.paint(g, width, height)
            } finally {
                g.dispose()
            }
        }

        private fun bindOnEdt(
            session: TerminalSession,
            onComplete: (Throwable?) -> Unit,
        ) {
            val binding = AtomicBoolean(true)
            var remaining = 3
            var setupComplete = false
            var setupFailed = false
            var completed = false
            var initializationFailure: Throwable? = null

            fun completeIfReady() {
                if (completed || !setupComplete) return
                val current = bindingIdentity === binding && binding.get()
                if (initializationFailure == null && !current) {
                    initializationFailure = CancellationException("Terminal session binding replaced")
                }
                if (!setupFailed && current && remaining != 0) return
                completed = true
                if (setupFailed && bindingIdentity === binding) {
                    try {
                        unbindOnEdt()
                    } catch (failure: Throwable) {
                        initializationFailure = preserveSwingFailure(initializationFailure, failure)
                    }
                }
                onComplete(initializationFailure)
            }

            val initialized: (Throwable?) -> Unit = { failure ->
                if (!completed) {
                    if (failure != null) initializationFailure = preserveSwingFailure(initializationFailure, failure)
                    remaining--
                    completeIfReady()
                }
            }
            try {
                initializeBindingOnEdt(session, binding, initialized)
            } catch (failure: Throwable) {
                setupFailed = true
                initializationFailure = preserveSwingFailure(initializationFailure, failure)
            }
            setupComplete = true
            completeIfReady()
        }

        private fun initializeBindingOnEdt(
            session: TerminalSession,
            binding: AtomicBoolean,
            initialized: (Throwable?) -> Unit,
        ) = selectionController.deferChanges {
            if (disposed) {
                initialized(CancellationException("Terminal view disposed"))
                return@deferChanges
            }
            popupCompletionCommand = null
            automaticSuggestionsSuppressed = false
            closeClipboardPasteScope()
            bindingIdentity.set(false)
            bindingIdentity = binding
            cleanupSwingResources(
                ::clearInlineShellSuggestion,
                initialize@{
                    if (!binding.get()) return@initialize
                    synchronized(resizePublicationLock) { resizeResultPending = false }
                    resizePublicationSession = null
                    suggestionScheduler?.stop()
                    inlineSuggestionScheduler?.stop()
                    bindingJob?.cancel(CancellationException("Terminal session binding replaced"))
                    mouseController.resetInput()
                    inputController.resetInput()
                    glyphRendererBinding?.close()
                    this.session = session
                    resizeCoalescer.bind(binding)
                    initialBindState = InitialBindState.AWAITING_POSITIVE_SIZE
                    initialBindBinding = binding
                    initialBindTarget = null
                    initialBindCallback = initialized
                    initialBindCallbackDelivered = false
                    initialBindToken = null
                    geometryNeedsRecoveryRetry = false
                    rejectionWaitingForOutstanding = false
                    automaticRetryDeadlineReady = false
                    automaticRetryDeadlineTarget = null
                    endAltResizeEmptyHoldOnEdt()
                    lastInstalledFrameResizeSequence = 0L
                    installedFrameBinding = null
                    glyphRendererBinding = session.attachGlyphRenderer()
                    sessionSettings = SessionSettingsState()
                    chrome.promptDecorationsAvailable = session.promptMarkersExpected || session.shellIntegrationState.recordCount() > 0
                    // Binding can remove the initial shell gutter reservation. Keep packing
                    // geometry consistent with the chrome used to calculate the visible grid.
                    preferredSize = preferredGridSize(settings.columns, settings.rows)
                    revalidate()
                    retainedViewport = null
                    resetRenderCaches()
                    updateMinimizedStateFromAncestor(initialized)
                    applySettingsToSession(session, settings, onComplete = initialized)
                    resetScrollbackState()
                    selectionController.resetBinding()
                    searchController.reset(renderCache.rows)
                    cancelAndHideShellSuggestionsOnEdt("Terminal session binding replaced")
                    if (!binding.get()) return@initialize
                    shellIntegrationDecorations.reset()
                    if (hostServices.scrollbarOverlayEnabled) scrollbarOverlay.handleExited()
                    visualGeometry.reset()
                    selectionController.stopSelectionDrag()
                    visualBellController.stop()
                    lastResizedColumns = NO_RESIZE_DIMENSION
                    lastResizedRows = NO_RESIZE_DIMENSION
                    lastResizedPixelWidth = NO_RESIZE_DIMENSION
                    lastResizedPixelHeight = NO_RESIZE_DIMENSION
                    renderFrameController.reset()
                    clearPointerHover()
                    hyperlinkDiscoveryController.reset()
                    advanceInitialBindingOnEdt()
                    if (!binding.get()) return@initialize
                    bindingJob =
                        componentScope.launch {
                            launch {
                                session.state.filterIsInstance<TerminalSessionState.Closed>().take(1).collect {
                                    if (this@SwingTerminal.session === session) {
                                        pasteJob?.cancel()
                                        suggestionScheduler?.stop()
                                        inlineSuggestionScheduler?.stop()
                                        cancelAndHideShellSuggestionsOnEdt("Terminal session closed")
                                        mouseController.resetInput()
                                        handlePublishedFrameOnEdt()
                                    }
                                }
                            }
                            launch {
                                session.renderGeneration
                                    .filter { it >= 0L }
                                    .collect {
                                        if (this@SwingTerminal.session === session) {
                                            handlePublishedFrameOnEdt()
                                            if (sharedSuggestionPresentation != null) {
                                                sharedSuggestionPresentation?.refresh()
                                            } else {
                                                inlineRequests.frameChanged()
                                            }
                                        }
                                    }
                            }
                            combine(session.shellIntegrationState.revision, session.state) { _, state -> state }
                                .takeWhile { it !is TerminalSessionState.Closed }
                                .collect {
                                    // Host metadata can be published inside a borrowed frame callback.
                                    // Defer header preparation, source reads and gutter resize until that frame is released.
                                    if (settings.stickyCommandHeadersEnabled ||
                                        settings.promptDecoration == SwingPromptDecoration.DIVIDER ||
                                        !chrome.promptDecorationsAvailable &&
                                        session.shellIntegrationState.recordCount() > 0
                                    ) {
                                        yield()
                                    }
                                    if (this@SwingTerminal.session !== session || session.isClosed || !renderCache.hasFrame) return@collect
                                    if (refreshShellIntegrationDecorations(session)) {
                                        if (hoveredPromptMarkerRow != NO_PROMPT_MARKER_ROW &&
                                            !shellIntegrationDecorations.isPromptMarkerInteractiveAt(hoveredPromptMarkerRow)
                                        ) {
                                            updateHoveredPromptMarker(NO_PROMPT_MARKER_ROW)
                                        }
                                        if (renderCache.scrollbackOffset !=
                                            viewportController.requestedOffset
                                        ) {
                                            requestRenderFromSession(session)
                                        }
                                        publishViewportState(renderCache.historySize)
                                        renderFrameController.repaintFrame(forceFullRepaint = true)
                                    }
                                }
                        }
                    var publishedFrameAvailable = false
                    session.readPublishedFrame {
                        publishedFrameAvailable = true
                    }
                    if (publishedFrameAvailable) {
                        handlePublishedFrameOnEdt()
                    }
                    requestRenderFromSession(session)
                    reconcileHyperlinksOnEdt()
                    publishViewportState(renderCache.historySize)
                    reconcileSuggestionSchedulerOnEdt()
                    repaint()
                },
            )
        }

        private fun unbindOnEdt() =
            selectionController.deferChanges {
                popupCompletionCommand = null
                closeClipboardPasteScope()
                bindingIdentity.set(false)
                val unbound = AtomicBoolean(false)
                bindingIdentity = unbound
                cleanupSwingResources(
                    ::clearInlineShellSuggestion,
                    { suggestionScheduler?.stop() },
                    { inlineSuggestionScheduler?.stop() },
                    {
                        val job = bindingJob
                        bindingJob = null
                        job?.cancel(CancellationException("Terminal session unbound"))
                    },
                    mouseController::resetInput,
                    inputController::resetInput,
                    { cancelAndHideShellSuggestionsOnEdt("Terminal session unbound") },
                    {
                        glyphRendererBinding?.close()
                        glyphRendererBinding = null
                        session = null
                        resizePublicationSession = null
                        synchronized(resizePublicationLock) {
                            resizeAnchorBinding = null
                            resizeResultPending = false
                        }
                        chrome.promptDecorationsAvailable = true
                        retainedViewport = null
                        resetRenderCaches()
                        resizeCoalescer.unbind()
                        initialBindState = InitialBindState.NONE
                        initialBindBinding = null
                        initialBindTarget = null
                        initialBindCallback = null
                        initialBindCallbackDelivered = false
                        initialBindToken = null
                        geometryNeedsRecoveryRetry = false
                        rejectionWaitingForOutstanding = false
                        automaticRetryDeadlineReady = false
                        automaticRetryDeadlineTarget = null
                        geometryEvaluationRequested = false
                    },
                    ::resetScrollbackState,
                    selectionController::resetBinding,
                    { searchController.reset(renderCache.rows) },
                    shellIntegrationDecorations::reset,
                    { if (hostServices.scrollbarOverlayEnabled) scrollbarOverlay.handleExited() },
                    visualGeometry::reset,
                    selectionController::stopSelectionDrag,
                    {
                        lastResizedColumns = NO_RESIZE_DIMENSION
                        lastResizedRows = NO_RESIZE_DIMENSION
                        lastResizedPixelWidth = NO_RESIZE_DIMENSION
                        lastResizedPixelHeight = NO_RESIZE_DIMENSION
                        renderFrameController.reset()
                    },
                    { clearPointerHover() },
                    hyperlinkDiscoveryController::reset,
                    ::clearResizeTrackingOnEdt,
                    { publishViewportState(0) },
                    ::repaint,
                    isCurrent = { bindingIdentity === unbound },
                )
            }

        private fun disposeOnEdt() {
            if (disposed) return
            disposed = true
            automaticSuggestionEligibilityRevision++
            cleanupSwingResources(
                ::unbindOnEdt,
                KetraTermImeSupport::resetComposing,
                ::detachAncestorWindow,
                { resizeCoalescer.dispose() },
                ::clearResizeTrackingOnEdt,
                cursorTimer::stop,
                visualBellController::stop,
                viewportController::finishScroll,
                selectionController::stopSelectionDrag,
                hyperlinkDiscoveryController::dispose,
                {
                    cancelAndHideShellSuggestionsOnEdt("Swing terminal disposed", SwingShellSuggestionCloseReason.DISPOSED)
                },
                selectionController::removeListeners,
                suggestionInvalidationListeners::clear,
                suggestionEligibilityListeners::clear,
                {
                    shellSuggestionProvider = null
                    inlineShellSuggestionProvider = null
                    shellSuggestionTarget = null
                    suggestionScheduler = null
                    inlineSuggestionScheduler = null
                },
                { suggestionFailureHandler = SwingShellSuggestionFailureHandler.LOGGING },
                {
                    val controller = shellSuggestionController
                    shellSuggestionController = null
                    controller?.close()
                },
                sessionMutations::close,
                { componentScope.cancel(CancellationException("Swing terminal disposed")) },
            )
        }

        private fun reloadSettingsOnEdt(onComplete: (Throwable?) -> Unit) {
            val binding = bindingIdentity
            val revision = ++settingsReloadRevision
            var pending = 0
            var setupComplete = false
            var completed = false
            var reloadFailure: Throwable? = null

            fun completeIfReady() {
                if (!setupComplete || completed || pending != 0) return
                completed = true
                if (reloadFailure == null && (disposed || bindingIdentity !== binding)) {
                    reloadFailure = CancellationException("Terminal session binding replaced")
                }
                onComplete(reloadFailure)
            }

            fun checkCurrent() {
                if (disposed || bindingIdentity !== binding || settingsReloadRevision != revision) {
                    throw CancellationException("Terminal settings reload superseded")
                }
            }

            fun submit(action: ((Throwable?) -> Unit) -> Unit) {
                pending++
                var delivered = false
                try {
                    action { failure ->
                        if (!delivered) {
                            delivered = true
                            if (failure != null) reloadFailure = preserveSwingFailure(reloadFailure, failure)
                            pending--
                            completeIfReady()
                        }
                    }
                } catch (failure: Throwable) {
                    if (!delivered) {
                        delivered = true
                        pending--
                    }
                    throw failure
                }
            }

            try {
                checkCurrent()
                applyViewSettingsOnEdt(::checkCurrent)
                session?.let { boundSession ->
                    submit { applySettingsToSession(boundSession, settings, it) }
                    checkCurrent()
                    submit {
                        requestGeometryNowOnEdt(
                            force = false,
                            publishWhenUnchanged = false,
                            propagateRejection = true,
                            onComplete = it,
                        )
                    }
                }
                checkCurrent()
            } catch (failure: Throwable) {
                reloadFailure = preserveSwingFailure(reloadFailure, failure)
            }
            setupComplete = true
            completeIfReady()
        }

        private fun applyViewSettingsOnEdt(checkCurrent: () -> Unit) {
            val previous = settings
            val next = settingsProvider.currentSettings()
            checkCurrent()
            val retry = !settingsApplied
            if (retry || next != previous) {
                val nextMetrics =
                    if (retry ||
                        next.font != previous.font ||
                        next.lineHeight != previous.lineHeight ||
                        next.columnSpacing != previous.columnSpacing
                    ) {
                        buildMetrics(next)
                    } else {
                        metrics
                    }
                checkCurrent()
                if (nextMetrics != metrics) {
                    gridPixelExtent(renderCache.columns, nextMetrics.cellWidth, 0)
                }
                val geometryChanged =
                    retry ||
                        nextMetrics != metrics ||
                        next.padding != previous.padding ||
                        next.alternateScreenPadding != previous.alternateScreenPadding ||
                        next.shellIntegrationDecorationGutterWidth != previous.shellIntegrationDecorationGutterWidth ||
                        next.promptDecoration != previous.promptDecoration
                if (geometryChanged) {
                    viewportController.finishScroll()
                    checkCurrent()
                }
                settingsApplied = false
                settings = next
                viewportController.smoothScrolling = next.smoothScrolling
                checkCurrent()
                if (retry || next.shellSuggestionStyle != previous.shellSuggestionStyle || next.font != previous.font) {
                    shellSuggestionController?.reloadAppearance()
                    checkCurrent()
                }
                if (retry ||
                    next.mouseReportingEnabled != previous.mouseReportingEnabled ||
                    next.alternateScreenWheelToArrowEnabled != previous.alternateScreenWheelToArrowEnabled
                ) {
                    mouseController.resetWheelInput()
                }
                metrics = nextMetrics
                if (retry || next.font != previous.font) {
                    font = next.font
                    checkCurrent()
                }
                if (retry || next.palette != previous.palette) {
                    background = Color(next.palette.defaultBackground, true)
                    checkCurrent()
                    foreground = Color(next.palette.defaultForeground, true)
                    checkCurrent()
                }
                if (retry || next.cursorBlinkMillis != previous.cursorBlinkMillis) configureCursorTimerOnEdt()
                if (retry ||
                    next.visualBellEnabled != previous.visualBellEnabled ||
                    next.visualBellColor != previous.visualBellColor ||
                    next.visualBellDurationMillis != previous.visualBellDurationMillis ||
                    next.visualBellEdgeThicknessPixels != previous.visualBellEdgeThicknessPixels
                ) {
                    configureVisualBellOnEdt()
                }
                if (geometryChanged) {
                    session?.let { refreshShellIntegrationDecorations(it) }
                    checkCurrent()
                    searchController.updateViewportHighlights()
                    checkCurrent()
                    clearPointerHover()
                    checkCurrent()
                    hyperlinkDiscoveryController.reconcile()
                    checkCurrent()
                    session?.let { requestRenderFromSession(it) }
                }
                if (geometryChanged || next.columns != previous.columns || next.rows != previous.rows) {
                    preferredSize = preferredGridSize(next.columns, next.rows)
                    checkCurrent()
                    revalidate()
                }
                if (retry || next.shellSuggestionAutomaticMode != previous.shellSuggestionAutomaticMode) {
                    if (activeSuggestionInteraction == null ||
                        activeSuggestionIsAutomatic ||
                        shellSuggestionController?.isRefreshing == true
                    ) {
                        cancelAndHideShellSuggestionsOnEdt("Automatic suggestion mode changed")
                        checkCurrent()
                        suggestionScheduler?.refresh()
                        checkCurrent()
                    }
                }
                updateAutomaticSuggestionEligibilityOnEdt()
                checkCurrent()
                reconcileSuggestionSchedulerOnEdt()
                checkCurrent()
                if (retry ||
                    next.osc8HyperlinkPresentation != previous.osc8HyperlinkPresentation ||
                    next.mouseReportingEnabled != previous.mouseReportingEnabled ||
                    next.osc8HyperlinkActivation != previous.osc8HyperlinkActivation
                ) {
                    reconcileHyperlinksOnEdt()
                    checkCurrent()
                }
                updateVisualViewportGeometry()
                checkCurrent()
                repaint()
            }
            if (!settings.smartSuggestionsEnabled) clearInlineShellSuggestion()
            checkCurrent()
            if (sharedSuggestionPopupEnabled != null && !settings.inlineShellSuggestionsEnabled) inlineRequests.close()
            checkCurrent()
            sharedSuggestionPresentation?.refresh()
            checkCurrent()
            settingsApplied = true
        }

        /**
         * Returns the current visible cell selection, or `null` when nothing is
         * selected. Linear selection columns are logical; block selection columns
         * are visual, as defined by [CellSelection].
         *
         * The returned snapshot is immutable and may be retained. Unchanged values
         * may share an instance; object identity is not part of this API's contract.
         *
         * This method may be called from any thread. Off-EDT callers wait for the
         * EDT to read the binding, selection, and viewport together. EDT callers
         * read directly.
         *
         * @return current selection, or `null`.
         */
        public fun currentSelection(): CellSelection? {
            if (!SwingUtilities.isEventDispatchThread()) {
                var selection: CellSelection? = null
                SwingUtilities.invokeAndWait { selection = currentSelection() }
                return selection
            }
            if (!renderCache.hasFrame) return null
            return selectionController.getViewportSelection(renderCache)
        }

        /**
         * Returns the complete retained selection on the EDT, or null.
         *
         * This describes the last applied frame and includes eviction observed there.
         * The immutable range includes offscreen rows and may be saved for restoration.
         * Unchanged ranges reuse their snapshot. Object identity is not an API guarantee.
         * Unbound and disposed components return null.
         *
         * @throws IllegalStateException outside the EDT.
         */
        public fun currentSelectionRange(): TerminalSelectionRange? {
            check(SwingUtilities.isEventDispatchThread()) { "selection access requires the EDT" }
            if (disposed || session == null) return null
            return selectionController.currentRange()
        }

        /**
         * Returns the complete retained selection's text on the EDT, or null when unavailable.
         *
         * Includes offscreen rows and closed-session output. Reads current session content,
         * joining soft-wrapped rows for linear selections and preserving row breaks for
         * block selections. Wide cells and grapheme clusters are copied completely.
         * A nonempty selection may return an empty string when only trimmed blanks remain.
         * Unbound and disposed components return null.
         *
         * This synchronous query may allocate in proportion to the selection. Prefer
         * [selectedTextAsync] for UI workflows. Uses the same extraction as [copySelectionToClipboard] without accessing the
         * clipboard, scrolling, focusing, or sending input. Eviction may clip selection;
         * invalidated layouts or buffer changes clear it. Resulting selection changes
         * notify listeners outside the frame lease. The returned string may be retained.
         * Returns null if content or layout changes during copying; text from different
         * revisions is never combined.
         *
         * @throws IllegalStateException outside the EDT.
         */
        public fun selectedText(): String? {
            check(SwingUtilities.isEventDispatchThread()) { "selection access requires the EDT" }
            if (disposed) return null
            val boundSession = session ?: return null
            return selectionController.getSelectedText(boundSession)
        }

        /**
         * Reads the captured selection off the EDT, including retained offscreen rows.
         * May be called from any coroutine. Returns null if selection, layout, or binding becomes
         * obsolete, or content changes during extraction. Wide cells, bidi block selection and
         * soft wrapping follow [selectedText]. Caller cancellation or an ended binding stops
         * work between bounded batches; cancellation and failures propagate to the caller.
         */
        public suspend fun selectedTextAsync(): String? =
            withContext(uiCoroutineDispatcher) {
                if (disposed) return@withContext null
                val bound = session ?: return@withContext null
                val range = selectionController.currentRange() ?: return@withContext null
                val read = selectionController.captureTextRead(bound) ?: return@withContext null
                val text = extractText(read)
                text.takeIf { selectionController.currentRange() === range }
            }

        /** Called on the EDT; the worker receives only a captured read and cancellation check. */
        private suspend fun extractText(read: TerminalTextRead): String? {
            val identity = bindingIdentity
            val text =
                withContext(textExtractionDispatcher) {
                    textExtractionMutex.withLock {
                        val context = currentCoroutineContext()
                        read {
                            context.ensureActive()
                            if (!identity.get()) throw CancellationException("Terminal binding ended during text extraction")
                        }
                    }
                }
            return text.takeIf { !disposed && bindingIdentity === identity && identity.get() }
        }

        private fun startCopy(
            selection: TerminalSelectionRange? = null,
            read: suspend () -> String?,
        ) {
            copyJob?.cancel()
            copyJob =
                componentScope.launch {
                    val request = coroutineContext.job
                    val listener =
                        selection?.let { expected ->
                            TerminalSelectionListener { _, current ->
                                if (current !== expected) request.cancel()
                            }
                        }
                    listener?.let(selectionController::addListener)
                    try {
                        val text = read() ?: return@launch
                        ensureActive()
                        hostServices.clipboardHandler.copyTextAsync(text)
                    } catch (cancelled: CancellationException) {
                        throw cancelled
                    } catch (failure: Exception) {
                        System.getLogger(SwingTerminal::class.java.name).log(System.Logger.Level.WARNING, "Terminal copy failed", failure)
                    } finally {
                        listener?.let(selectionController::removeListener)
                    }
                }
        }

        /**
         * Creates a range in the current binding and layout without changing selection.
         *
         * Use absolute retained rows and half-open cell edges, as defined by
         * [TerminalSelectionRange]. Both endpoint rows must remain retained.
         * Returns null for unavailable bindings, pending layout changes, or coordinates beyond current bounds.
         * Empty ranges are valid and clear selection when applied.
         * This reads metadata only; it does not scroll, focus, or send input.
         *
         * @throws IllegalArgumentException for negative coordinates.
         * @throws IllegalStateException outside the EDT or after disposal.
         */
        @JvmOverloads
        public fun createSelectionRange(
            anchorColumn: Int,
            anchorAbsoluteRow: Long,
            caretColumn: Int,
            caretAbsoluteRow: Long,
            isBlock: Boolean = false,
        ): TerminalSelectionRange? {
            checkSelectionAccess()
            require(anchorColumn >= 0 && caretColumn >= 0) { "selection columns must be nonnegative" }
            require(anchorAbsoluteRow >= 0 && caretAbsoluteRow >= 0) { "selection rows must be nonnegative" }
            val boundSession = session ?: return null
            var range: TerminalSelectionRange? = null
            boundSession.readRenderFrame { frame ->
                range = selectionController.createRange(frame, anchorColumn, anchorAbsoluteRow, caretColumn, caretAbsoluteRow, isBlock)
            }
            return range
        }

        /**
         * Sets or restores a complete range on the EDT.
         *
         * Returns false for another binding, an invalidated layout, or evicted endpoints.
         * Validation and application share one frame lease. Rejection does not apply
         * the requested range or change the current selection.
         * Successful assignment ends mouse dragging without scrolling, focusing,
         * sending input, or copying text. Closed sessions support this operation.
         *
         * @throws IllegalStateException outside the EDT or after disposal.
         */
        public fun setSelection(range: TerminalSelectionRange): Boolean {
            checkSelectionAccess()
            val boundSession = session ?: return false
            var accepted = false
            boundSession.readRenderFrame { frame ->
                accepted = selectionController.setRange(range, frame)
            }
            selectionController.publishChange()
            return accepted
        }

        /**
         * Clears selection and stops mouse dragging on the EDT.
         *
         * This leaves terminal content, input, viewport, focus, and clipboard unchanged.
         * Repeated clearing and clearing an unbound component are harmless.
         *
         * @throws IllegalStateException outside the EDT or after disposal.
         */
        public fun clearSelection() {
            checkSelectionAccess()
            selectionController.clearSelection()
        }

        /**
         * Registers a synchronous EDT observer without an initial callback.
         *
         * Registering the same listener instance twice has no effect.
         * Listeners survive rebinding and are released on disposal, after the final
         * selection clear. See [TerminalSelectionListener] for delivery semantics.
         *
         * @throws IllegalStateException outside the EDT or after disposal.
         */
        public fun addSelectionListener(listener: TerminalSelectionListener) {
            checkSelectionAccess()
            selectionController.addListener(listener)
        }

        /**
         * Removes a selection observer on the EDT.
         *
         * Removal is harmless when absent or after disposal.
         * @throws IllegalStateException outside the EDT.
         */
        public fun removeSelectionListener(listener: TerminalSelectionListener) {
            check(SwingUtilities.isEventDispatchThread()) { "selection access requires the EDT" }
            selectionController.removeListener(listener)
        }

        private fun checkSelectionAccess() {
            check(SwingUtilities.isEventDispatchThread()) { "selection access requires the EDT" }
            check(!disposed) { "Swing terminal is disposed" }
        }

        /**
         * Copies a displayed cell's visible bounds into caller-owned storage on the EDT.
         *
         * Coordinates are zero-based logical columns and rows of the displayed frame,
         * before bidi permutation. The result uses component-local Swing pixels and
         * includes the active buffer's padding, prompt gutter, and fractional scrolling.
         * Partially visible cells return clipped bounds. Invalid coordinates, unavailable
         * frames, unbound/disposed views, and cells outside the content viewport return
         * `false` and clear [destination]. This performs no refresh or transport work.
         * Hosts convert these bounds to screen coordinates when positioning native popups.
         * Each leading/trailing half of wide text describes one physical grid cell.
         *
         * @throws IllegalStateException when called outside the EDT.
         */
        public fun copyCellBounds(
            column: Int,
            row: Int,
            destination: Rectangle,
        ): Boolean {
            check(SwingUtilities.isEventDispatchThread()) { "cell bounds must be read on the EDT" }
            if (disposed || session == null) {
                destination.setBounds(0, 0, 0, 0)
                return false
            }
            updateChromeLayout()
            val buffer = renderCache.activeBuffer
            return visualGeometry.copyCellBounds(
                renderCache,
                metrics,
                column,
                row,
                chrome.left(settings, buffer),
                chrome.top(settings, buffer),
                width - chrome.right(settings, buffer),
                height - chrome.bottom(settings, buffer),
                destination,
            )
        }

        /**
         * Copies the displayed cell under component-local Swing pixels [x], [y]
         * into caller-owned [destination] on the EDT.
         *
         * The point's x is a zero-based logical column, before bidi permutation;
         * its y is a zero-based row of the displayed frame, matching [copyCellBounds].
         * Rows are not absolute retained-history rows or live-screen coordinates.
         * The position describes the currently displayed frame and can change after
         * scrolling, frame publication, or layout changes.
         *
         * Active-buffer padding, prompt gutters/dividers, fractional scrolling and
         * clipping follow the shared display geometry. Wide leading and trailing
         * halves return their own physical grid cells; blank cells are valid hits.
         * Fractionally rounded adjacent cell bounds may share a boundary pixel;
         * row selection follows the same fractional mapping as pointer input.
         *
         * Returns `false` and sets [destination] to `(-1, -1)` outside displayed
         * cells, including decoration bands, or for unavailable frames and
         * unbound/disposed views. Points are never clamped to a nearby cell.
         * Reuse one [Point] across calls; no result object is allocated. Existing
         * bidi caches may rebuild for changed text. This performs no frame refresh
         * or transport work.
         *
         * @return `true` when [destination] contains a displayed physical cell.
         * @throws IllegalStateException when called outside the EDT.
         */
        public fun copyCellPositionAt(
            x: Int,
            y: Int,
            destination: Point,
        ): Boolean {
            check(SwingUtilities.isEventDispatchThread()) { "cell positions must be read on the EDT" }
            if (disposed || session == null) {
                destination.setLocation(-1, -1)
                return false
            }
            updateChromeLayout()
            val buffer = renderCache.activeBuffer
            return visualGeometry.copyCellPositionAt(
                renderCache,
                metrics,
                x,
                y,
                chrome.left(settings, buffer),
                chrome.top(settings, buffer),
                width - chrome.right(settings, buffer),
                height - chrome.bottom(settings, buffer),
                destination,
            )
        }

        /**
         * Selects provider diagnostics for this view on the EDT; null restores logging.
         *
         * Reports each current provider failure once, after cancelling its work and
         * hiding suggestions. Cancellation and obsolete requests are excluded.
         * The callback runs on the EDT and may start a new request. Disposal releases
         * it; rebinding retains the view-owned handler. Callback failures are logged,
         * while callback cancellation propagates.
         *
         * @throws IllegalStateException when called outside the EDT or after disposal.
         */
        @ExperimentalShellSuggestionsApi
        public fun setShellSuggestionFailureHandler(handler: SwingShellSuggestionFailureHandler?) {
            check(SwingUtilities.isEventDispatchThread()) { "suggestion diagnostics must be configured on the EDT" }
            check(!disposed) { "Swing terminal is disposed" }
            suggestionFailureHandler = handler ?: SwingShellSuggestionFailureHandler.LOGGING
        }

        /**
         * Selects all retained terminal text.
         *
         * The selection spans available scrollback and the live render grid. It
         * cannot include rows already discarded by the configured scrollback
         * capacity.
         *
         * @return `true` when a bound session and non-empty render cache allowed
         * a selection to be created.
         */
        public fun selectAll(): Boolean {
            if (!SwingUtilities.isEventDispatchThread()) return false
            if (!renderCache.hasFrame) return false
            val firstAbsoluteRow = renderCache.discardedCount
            var lastAbsoluteRow = renderCache.discardedCount + renderCache.historySize + renderCache.rows - 1L
            if (session?.state?.value is TerminalSessionState.Closed) {
                session?.readRenderFrame {
                    lastAbsoluteRow = it.discardedCount + it.historySize + it.rows - 1L
                }
            }
            selectionController.selectAbsoluteRows(firstAbsoluteRow, lastAbsoluteRow, renderCache.columns)
            repaint()
            return true
        }

        /**
         * Schedules a cancellable background search (literal by default). This does not wait for results.
         *
         * The search covers retained scrollback plus the live grid snapshot exposed
         * through the bound session's render-frame reader. Hosts own any visible
         * search UI and call this method when their query changes.
         * Observe [searchState] for completion or failure. Results are refreshed in
         * completed passes while output continues, not an atomic snapshot of all history.
         *
         * @param query text to find, or a Java regular expression when [setSearchRegex] is enabled.
         */
        public fun search(query: String) {
            runOnEdt {
                searchController.search(query)
            }
        }

        /**
         * Clears the current terminal-buffer search query and highlights.
         */
        public fun clearSearch() {
            runOnEdt {
                searchController.clear()
            }
        }

        /**
         * Selects the next search result when a search query is active.
         * While searching, navigates the last completed pass; does nothing when no results are available.
         */
        public fun selectNextSearchResult() {
            runOnEdt {
                searchController.findNext()
            }
        }

        /**
         * Selects the previous search result when a search query is active.
         * While searching, navigates the last completed pass; does nothing when no results are available.
         */
        public fun selectPreviousSearchResult() {
            runOnEdt {
                searchController.findPrevious()
            }
        }

        /**
         * Configures whether terminal-buffer search is case-sensitive.
         *
         * @param caseSensitive `true` to match case exactly, `false` for
         * case-insensitive search.
         */
        public fun setSearchCaseSensitive(caseSensitive: Boolean) {
            runOnEdt {
                searchController.setIgnoreCase(!caseSensitive)
            }
        }

        /**
         * Requires word boundaries around matches. Disabled by default; changing it restarts the current search.
         * Unicode letters, digits, combining marks, connector punctuation and join controls are word characters.
         * Applies to both literal and regex searches; this setting survives [clearSearch].
         */
        public fun setSearchWholeWord(wholeWord: Boolean) {
            runOnEdt { searchController.setWholeWord(wholeWord) }
        }

        /**
         * Enables Java regular expressions. Disabled by default; changing it restarts the current search.
         * Patterns match one logical line at a time, including soft wraps, with trailing ASCII spaces trimmed.
         * Empty matches are ignored. Invalid patterns are reported through [searchState].
         * Matching runs off the EDT and is cancellable. This setting survives [clearSearch].
         */
        public fun setSearchRegex(regex: Boolean) {
            runOnEdt { searchController.setRegex(regex) }
        }

        /**
         * Returns the current search result snapshot.
         *
         * Must be called on the EDT: this reads live search-controller state
         * synchronously. The returned immutable value may be retained or passed
         * to another thread.
         *
         * @return current terminal search state.
         */
        public fun currentSearchState(): TerminalSearchState = searchController.state()

        /**
         * Immutable search state, safe to observe from any thread. UI collectors must
         * use the EDT and cancel collection when their view closes. Counts describe
         * the last completed pass; [TerminalSearchState.isSearching] marks pending work.
         * Clearing or unbinding cancels obsolete work; disposing cancels the worker.
         */
        public val searchState: StateFlow<TerminalSearchState> get() = searchController.states

        /** Whether a configured suggestion provider is available. Read on the EDT. */
        @ExperimentalShellSuggestionsApi
        public val hasShellSuggestionProvider: Boolean
            get() {
                check(SwingUtilities.isEventDispatchThread()) { "suggestion configuration must be read on the EDT" }
                return shellSuggestionProvider != null
            }

        /**
         * Installs a host-owned provider or disables configured suggestions with null.
         * Call on the EDT, before or after binding. Replacement cancels existing requests
         * without closing either provider. The provider survives unbinding and rebinding;
         * host metadata must describe the current session when [SwingShellSuggestionProvider.open] captures it.
         * Automatic observation runs only while a session, provider or custom target, and
         * the automatic-suggestion setting are available. Explicit custom interactions remain independent.
         */
        @ExperimentalShellSuggestionsApi
        public fun setShellSuggestionProvider(provider: SwingShellSuggestionProvider?) {
            setShellSuggestionProviderOnEdt(provider, sharedPopupEnabled = null)
        }

        /**
         * Uses one source, debounce and ranking for inline text and the built-in popup.
         * Each ranking is presented on the EDT: the best result is tried inline first, and
         * the popup receives the remaining rows, or all rows when inline cannot render.
         * Deliberate popup browsing keeps its rows stable and suppresses inline text.
         * [popupEnabled] also controls explicit popup availability; inline uses its normal
         * settings. Automatic work uses [SwingSettings.shellSuggestionDebounceMillis].
         * This replaces any independent inline provider. Call on the EDT.
         */
        @JvmOverloads
        @ExperimentalShellSuggestionsApi
        public fun setSharedShellSuggestionProvider(
            provider: SwingShellSuggestionProvider?,
            popupEnabled: Boolean = true,
        ) {
            setShellSuggestionTarget(null)
            setShellSuggestionProviderOnEdt(provider, popupEnabled)
        }

        private fun setShellSuggestionProviderOnEdt(
            provider: SwingShellSuggestionProvider?,
            sharedPopupEnabled: Boolean?,
        ) {
            check(SwingUtilities.isEventDispatchThread()) { "suggestion providers must be configured on the EDT" }
            if (disposed) return
            val sameMode = (sharedSuggestionPopupEnabled != null) == (sharedPopupEnabled != null)
            sharedSuggestionPopupEnabled = sharedPopupEnabled
            if (shellSuggestionProvider === provider && sameMode) {
                sharedSuggestionPresentation?.refresh()
                updateAutomaticSuggestionEligibilityOnEdt()
                reconcileSuggestionSchedulerOnEdt()
                return
            }
            if (sharedPopupEnabled != null) {
                inlineShellSuggestionProvider = null
                inlineSuggestionScheduler?.stop()
                inlineRequests.close()
            }
            shellSuggestionProvider = provider
            popupCompletionCommand = null
            val revision = ++suggestionConfigurationRevision
            suggestionScheduler?.stop()
            cancelAndHideShellSuggestionsOnEdt("Shell suggestion provider replaced")
            if (!disposed && suggestionConfigurationRevision == revision) {
                updateAutomaticSuggestionEligibilityOnEdt()
                reconcileSuggestionSchedulerOnEdt()
            }
        }

        /**
         * Routes automatic captured interactions to a host-owned surface; null selects embedded presentation.
         * Call on the EDT. Replacement cancels pending requests and hides the old surface.
         * The host owns target resources. Explicit interaction and presentation methods are unaffected.
         */
        @ExperimentalShellSuggestionsApi
        public fun setShellSuggestionTarget(target: SwingShellSuggestionTarget?) {
            check(SwingUtilities.isEventDispatchThread()) { "suggestion targets must be configured on the EDT" }
            if (disposed || shellSuggestionTarget === target) return
            if (target != null && sharedSuggestionPopupEnabled != null) {
                setShellSuggestionProviderOnEdt(shellSuggestionProvider, sharedPopupEnabled = null)
            }
            val previous = shellSuggestionTarget
            shellSuggestionTarget = target
            popupCompletionCommand = null
            val revision = ++suggestionConfigurationRevision
            suggestionScheduler?.stop()
            val cancellationRevision = suggestionRevision + 1
            cleanupSwingResources(
                { cancelAndHideShellSuggestionsOnEdt("Shell suggestion target replaced") },
                { hideCapturedSuggestionTarget(previous, cancellationRevision) },
            )
            if (!disposed && suggestionConfigurationRevision == revision) reconcileSuggestionSchedulerOnEdt()
        }

        /**
         * Invalidates pending and displayed suggestions after host context changes, such as a new directory.
         * Call on the EDT. The next eligible automatic request runs after the normal debounce interval;
         * explicit suggestions must be requested again when automatic popups are disabled.
         */
        @ExperimentalShellSuggestionsApi
        public fun refreshShellSuggestions() {
            check(SwingUtilities.isEventDispatchThread()) { "suggestions must refresh on the EDT" }
            if (disposed) return
            val revision = suggestionRevision + 1
            cancelAndHideShellSuggestionsOnEdt("Shell suggestion context refreshed")
            if (!disposed && suggestionRevision == revision) suggestionScheduler?.refresh()
        }

        private fun reconcileSuggestionSchedulerOnEdt() {
            reconcileInlineSuggestionSchedulerOnEdt()
            val bound = session
            if (disposed ||
                bound == null ||
                bound.isClosed ||
                !settings.smartSuggestionsEnabled ||
                !automaticSharedSuggestionsEnabled() ||
                shellSuggestionProvider == null &&
                shellSuggestionTarget == null
            ) {
                suggestionScheduler?.stop()
                return
            }
            val scheduler =
                suggestionScheduler ?: SwingShellSuggestionScheduler(
                    observationScope = componentScope,
                    edtDispatcher = suggestionDispatcher ?: uiCoroutineDispatcher,
                    isFocused = { terminalFocused },
                    isEligible = {
                        isAutomaticShellSuggestionEligible() &&
                            !automaticSuggestionsSuppressed &&
                            !inlineCompositionActive
                    },
                    isRequestCurrent = {
                        activeSuggestionInteraction?.let { it.isActive && it.contextIsCurrent?.invoke() != false } == true
                    },
                    requestSuggestions = { snapshot, feedback ->
                        val provider = shellSuggestionProvider
                        val target = shellSuggestionTarget
                        val interaction = beginShellSuggestionInteraction(snapshot, SwingShellSuggestionTrigger.AUTOMATIC, feedback)
                        if (interaction != null) {
                            if (target != null) {
                                try {
                                    target.requestSuggestions(interaction)
                                } catch (failure: Throwable) {
                                    try {
                                        interaction.close()
                                    } catch (cleanupFailure: Throwable) {
                                        preserveSwingFailure(failure, cleanupFailure)
                                    }
                                    throw failure
                                }
                            } else if (provider != null) {
                                presentShellSuggestions(interaction)
                                requestShellSuggestions(interaction, provider)
                            }
                        }
                        interaction != null
                    },
                    hideSuggestions = { refreshing ->
                        if (activeSuggestionIsAutomatic || shellSuggestionController?.isRefreshing == true) {
                            cancelAndHideShellSuggestionsOnEdt("Automatic shell suggestions hidden", retainPresentation = refreshing)
                        }
                    },
                    debounceMillis = settings.shellSuggestionDebounceMillis,
                    minimumNonWhitespaceCharacters = if (sharedSuggestionPopupEnabled != null) 1 else 2,
                ).also { suggestionScheduler = it }
            scheduler.updateDebounceMillis(settings.shellSuggestionDebounceMillis)
            scheduler.start(bound)
            if (activeSuggestionInteraction != null && !activeSuggestionIsAutomatic) scheduler.onExplicitRequest()
        }

        private fun reconcileInlineSuggestionSchedulerOnEdt() {
            if (sharedSuggestionPopupEnabled != null) {
                inlineSuggestionScheduler?.stop()
                return
            }
            val bound = session
            if (disposed ||
                bound == null ||
                bound.isClosed ||
                !settings.smartSuggestionsEnabled ||
                !settings.inlineShellSuggestionsEnabled ||
                inlineShellSuggestionProvider == null
            ) {
                inlineSuggestionScheduler?.stop()
                if (inlineRequests.isAutomatic) inlineRequests.close()
                return
            }
            val scheduler =
                inlineSuggestionScheduler ?: SwingShellSuggestionScheduler(
                    observationScope = componentScope,
                    edtDispatcher = suggestionDispatcher ?: uiCoroutineDispatcher,
                    isFocused = { terminalFocused },
                    isEligible = { !automaticSuggestionsSuppressed && isInlineSuggestionEligibleOnEdt() },
                    isRequestCurrent = inlineRequests::isRequestCurrent,
                    requestSuggestions = { _, feedback ->
                        val provider = inlineShellSuggestionProvider
                        val interaction =
                            if (provider == null) {
                                null
                            } else {
                                inlineRequests.begin(
                                    feedback = { event ->
                                        feedback.onSuggestionFeedback(event)
                                        if (event.kind == SwingShellSuggestionFeedbackKind.DISMISSED) {
                                            inlineSuggestionScheduler?.onInvalidated(dismissed = true)
                                        }
                                    },
                                    automatic = true,
                                )
                            }
                        if (interaction != null && provider != null) inlineRequests.request(interaction, provider)
                        interaction != null
                    },
                    hideSuggestions = { if (inlineRequests.isAutomatic) inlineRequests.close() },
                    debounceMillis = settings.inlineShellSuggestionDebounceMillis,
                    minimumNonWhitespaceCharacters = 1,
                ).also { inlineSuggestionScheduler = it }
            scheduler.updateDebounceMillis(settings.inlineShellSuggestionDebounceMillis)
            scheduler.start(bound, observeCommandInventory = false)
        }

        private fun isInlineSuggestionEligibleOnEdt(): Boolean =
            !disposed &&
                bindingIdentity.get() &&
                settings.smartSuggestionsEnabled &&
                terminalFocused &&
                ancestorWindow?.isFocused != false &&
                !inlineCompositionActive &&
                isLiveViewportOnEdt() &&
                selectionController.currentRange() == null

        private fun updateInlineSuggestionEligibilityOnEdt() {
            val eligible = isInlineSuggestionEligibleOnEdt()
            if (inlineSuggestionEligible == eligible) return
            inlineSuggestionEligible = eligible
            inlineSuggestionScheduler?.onEligibilityChanged(eligible)
        }

        /**
         * Captures one command-line editing capability before asynchronous provider work.
         *
         * Call on the EDT. The returned interaction is independent of popup mounting: hosts can
         * publish their own results or use [requestShellSuggestions] with any Swing/IntelliJ UI.
         * A new request supersedes the previous interaction, except automatic requests cannot
         * replace a valid explicit interaction. Input, session rebinding, disposal, and ineligible
         * viewport/settings close it. Null means an explicit interaction takes priority or the
         * request or editing target is unavailable. Source completion does not invalidate a
         * displayed final publication.
         * By default editing is captured from the bound session; an unbound view is display-only.
         * Supply [editTarget] for a host editor, or [SwingShellSuggestionEditTarget.NONE] for display-only results.
         * Hosts publishing results directly must first confirm a session snapshot marked
         * [TerminalShellCommandLineSnapshot.requiresShellConfirmation] through
         * [TerminalSession.requestShellCompletions]. [requestShellSuggestions] performs that check
         * before collecting a provider; conditional session admission also rejects unconfirmed edits.
         * Automatic and explicit provider requests use the same native confirmation before collecting suggestions.
         * Session-backed interactions retain their original edit authority across native-query redraws;
         * presentation changes alone do not replace a pending or confirmed interaction.
         */
        @JvmOverloads
        @ExperimentalShellSuggestionsApi
        public fun beginShellSuggestionInteraction(
            request: SwingShellSuggestionRequest,
            trigger: SwingShellSuggestionTrigger = SwingShellSuggestionTrigger.EXPLICIT,
            feedbackHandler: SwingShellSuggestionFeedbackHandler = SwingShellSuggestionFeedbackHandler.NONE,
            editTarget: SwingShellSuggestionEditTarget? = null,
        ): SwingShellSuggestionInteraction? {
            check(SwingUtilities.isEventDispatchThread()) { "suggestion capture must run on the EDT" }
            val automatic = trigger == SwingShellSuggestionTrigger.AUTOMATIC
            val effectiveRequest =
                if (automatic && settings.shellSuggestionAutomaticMode == SwingShellSuggestionAutomaticMode.PARAMETERS_ONLY) {
                    request.copy(includeCommandNames = false)
                } else {
                    request
                }
            if (!prepareShellSuggestionRequestOnEdt(automatic)) return null
            if (automatic && automaticSuggestionsSuppressed) return null
            if (automatic && !activeSuggestionIsAutomatic) {
                val revision = suggestionRevision
                if (activeSuggestionInteraction?.validateContext() == true || suggestionRevision != revision) return null
            }
            val bound = session
            val observed =
                bound?.activeShellCommandLine()?.takeIf {
                    it.commandText == effectiveRequest.commandText && it.cursorOffset == effectiveRequest.cursorOffset
                }
            val revision = suggestionRevision + 1
            cancelAndHideShellSuggestionsOnEdt(
                "Shell suggestion request replaced",
                SwingShellSuggestionCloseReason.SUPERSEDED,
                retainPresentation = automatic,
            )
            if (suggestionRevision != revision || session !== bound || !prepareShellSuggestionRequestOnEdt(automatic)) return null
            var sessionEditContext: TerminalCommandEditContext? = null
            val captured =
                when {
                    editTarget != null -> editTarget.capture(effectiveRequest)
                    bound != null -> {
                        sessionEditContext = bound.captureCommandEdit()
                        SwingShellSuggestionEditTarget.captureSessionEdit(bound, effectiveRequest, sessionEditContext)
                    }
                    else -> SwingShellSuggestionHandler.NONE
                } ?: run {
                    if (suggestionRevision == revision) shellSuggestionController?.hide()
                    return null
                }
            val expected = sessionEditContext
            val contextIsCurrent: (() -> Boolean)? =
                when {
                    bound != null && expected != null -> ({ bound.isCommandEditCurrent(expected) })
                    bound != null && observed != null -> ({ !bound.isClosed && bound.activeShellCommandLine() == observed })
                    else -> null
                }
            if (disposed ||
                suggestionRevision != revision ||
                session !== bound ||
                contextIsCurrent?.invoke() == false
            ) {
                captured.close()
                if (suggestionRevision == revision) shellSuggestionController?.hide()
                return null
            }
            val handler =
                object : SwingShellSuggestionHandler {
                    override fun tryAccept(acceptance: SwingShellSuggestionAcceptance): SwingShellSuggestionAcceptanceResult =
                        if (disposed || session !== bound || suggestionRevision != revision) {
                            SwingShellSuggestionAcceptanceResult.STALE_CONTEXT
                        } else {
                            val identity = bindingIdentity
                            captured.tryAccept(acceptance).also { result ->
                                if (result == SwingShellSuggestionAcceptanceResult.ACCEPTED &&
                                    !disposed &&
                                    session === bound &&
                                    bindingIdentity === identity &&
                                    identity.get()
                                ) {
                                    if (bound != null && expected != null) {
                                        popupCompletionCommand = acceptance.suggestion.commandTextAfterReplacement(acceptance.request)
                                        observePopupCompletion(bound)
                                    } else {
                                        popupCompletionCommand = null
                                    }
                                    inlineRequests.refreshPresentation()
                                }
                            }
                        }

                    override fun close() = captured.close()
                }
            val interaction = SwingShellSuggestionInteraction(effectiveRequest, handler, feedbackHandler)
            interaction.sessionEditContext = sessionEditContext
            interaction.contextIsCurrent = contextIsCurrent
            val scope = CoroutineScope(componentScope.coroutineContext + Job(componentJob) + CoroutineName("shell-suggestions"))
            activeSuggestionInteraction = interaction
            activeSuggestionIsAutomatic = automatic
            val presentationTarget = shellSuggestionTarget.takeIf { automatic }
            activeSuggestionTarget = presentationTarget
            suggestionScope = scope
            suggestionAnchorColumn = 0
            suggestionAnchorRow = 0
            interaction.addChangeListener(
                object : SwingShellSuggestionInteractionListener {
                    override fun onInteractionChanged(interaction: SwingShellSuggestionInteraction) {
                        if (interaction.isActive) return
                        interaction.removeChangeListener(this)
                        if (activeSuggestionInteraction !== interaction) return
                        sharedSuggestionPresentation?.close()
                        sharedSuggestionPresentation = null
                        activeSuggestionInteraction = null
                        activeSuggestionIsAutomatic = false
                        activeSuggestionTarget = null
                        suggestionScope = null
                        scope.cancel(CancellationException("Shell suggestion interaction ended"))
                        cleanupSwingResources(
                            { shellSuggestionController?.hide() },
                            { hideCapturedSuggestionTarget(presentationTarget, revision) },
                            {
                                if (!interaction.isClosed || interaction.closeReason == SwingShellSuggestionCloseReason.DISMISSED) {
                                    if (suggestionRevision == revision) {
                                        automaticSuggestionsSuppressed = true
                                        suggestionScheduler?.onInvalidated(
                                            dismissed = interaction.closeReason == SwingShellSuggestionCloseReason.DISMISSED,
                                        )
                                    }
                                    for (listener in suggestionInvalidationListeners) {
                                        if (suggestionRevision != revision) break
                                        listener.onShellSuggestionsInvalidated()
                                    }
                                }
                            },
                            {
                                if (automatic &&
                                    interaction.closeReason == SwingShellSuggestionCloseReason.INVALIDATED &&
                                    suggestionRevision == revision
                                ) {
                                    suggestionScheduler?.refresh()
                                }
                            },
                        )
                    }
                },
            )
            if (!automatic) suggestionScheduler?.onExplicitRequest()
            if (bound != null && contextIsCurrent != null) {
                scope.launch {
                    bound.commandEditChanges.collect {
                        if (activeSuggestionInteraction === interaction &&
                            (session !== bound || !contextIsCurrent())
                        ) {
                            cancelAndHideShellSuggestionsOnEdt(
                                "Active shell command changed",
                                SwingShellSuggestionCloseReason.INVALIDATED,
                                retainPresentation = automatic,
                                contextInvalidated = true,
                            )
                        }
                    }
                }
            }
            return interaction.takeIf { activeSuggestionInteraction === it && it.isActive }
        }

        /**
         * Captures the bound session's command line on the EDT, without mounting a popup.
         * Provisional snapshots still require native confirmation before direct publication;
         * [requestShellSuggestions] handles confirmation for provider-backed interactions.
         */
        @JvmOverloads
        @ExperimentalShellSuggestionsApi
        public fun beginActiveShellSuggestionInteraction(
            trigger: SwingShellSuggestionTrigger = SwingShellSuggestionTrigger.EXPLICIT,
            feedbackHandler: SwingShellSuggestionFeedbackHandler = SwingShellSuggestionFeedbackHandler.NONE,
            editTarget: SwingShellSuggestionEditTarget? = null,
        ): SwingShellSuggestionInteraction? {
            check(SwingUtilities.isEventDispatchThread()) { "suggestion capture must run on the EDT" }
            if (!prepareShellSuggestionRequestOnEdt(trigger == SwingShellSuggestionTrigger.AUTOMATIC)) return null
            val snapshot = session?.activeShellCommandLine()
            if (snapshot == null || session?.isClosed != false) {
                cancelAndHideShellSuggestionsOnEdt("Active shell command is unavailable", SwingShellSuggestionCloseReason.INVALIDATED)
                return null
            }
            return beginShellSuggestionInteraction(snapshot, trigger, feedbackHandler, editTarget)
        }

        private fun beginShellSuggestionInteraction(
            snapshot: TerminalShellCommandLineSnapshot,
            trigger: SwingShellSuggestionTrigger,
            feedbackHandler: SwingShellSuggestionFeedbackHandler,
            editTarget: SwingShellSuggestionEditTarget? = null,
        ): SwingShellSuggestionInteraction? {
            val interaction =
                beginShellSuggestionInteraction(
                    SwingShellSuggestionRequest(snapshot.commandText, snapshot.cursorOffset),
                    trigger,
                    feedbackHandler,
                    editTarget,
                ) ?: return null
            suggestionAnchorColumn = snapshot.cursorColumn
            suggestionAnchorRow = snapshot.cursorRow
            return interaction
        }

        /**
         * Mounts the standard embedded presentation for an already captured interaction on the EDT.
         * Hosts using detached or native UI can consume the interaction directly instead.
         * Placement belongs to this adapter and is independent of provider request data.
         */
        @JvmOverloads
        @ExperimentalShellSuggestionsApi
        public fun presentShellSuggestions(
            interaction: SwingShellSuggestionInteraction,
            anchorColumn: Int = suggestionAnchorColumn,
            anchorRow: Int = suggestionAnchorRow,
        ) {
            check(SwingUtilities.isEventDispatchThread()) { "suggestion presentation must run on the EDT" }
            require(anchorColumn >= 0 && anchorRow >= 0) { "suggestion anchor must be nonnegative" }
            if (activeSuggestionInteraction !== interaction || !interaction.isActive) return
            if (activeSuggestionIsAutomatic && automaticSuggestionsSuppressed) return
            getOrCreateShellSuggestionController().present(interaction, anchorColumn, anchorRow, explicit = !activeSuggestionIsAutomatic)
            doLayout()
        }

        /**
         * Opens a source on the EDT and collects it off the EDT into an existing interaction.
         * This does not mount UI. Its request-specific observer is captured before collection.
         * Closing the interaction cancels collection; final visible results survive stream completion.
         * Each interaction accepts one provider collection. Combine independent sources in the provider.
         * Provisional session input is confirmed against the original captured edit context before
         * collecting provider results. A stale context requires a new interaction; confirmation never
         * replaces the existing handler's editing authority. Custom edit targets own that contract.
         */
        @ExperimentalShellSuggestionsApi
        public fun requestShellSuggestions(
            interaction: SwingShellSuggestionInteraction,
            provider: SwingShellSuggestionProvider,
        ) {
            check(SwingUtilities.isEventDispatchThread()) { "suggestion source capture must run on the EDT" }
            if (activeSuggestionInteraction !== interaction || !interaction.isActive) return
            val scope = suggestionScope ?: return
            val bound = session
            val sessionEditContext = interaction.sessionEditContext
            val snapshot = sessionEditContext?.commandLine ?: bound?.activeShellCommandLine()
            val requiresConfirmation =
                snapshot?.requiresShellConfirmation == true &&
                    snapshot.commandText == interaction.request.commandText &&
                    snapshot.cursorOffset == interaction.request.cursorOffset
            interaction.beginSource()
            val source =
                try {
                    provider.open(interaction.request)
                } catch (failure: Exception) {
                    if (failure is CancellationException) {
                        if (activeSuggestionInteraction === interaction) {
                            cancelAndHideShellSuggestionsOnEdt("Shell suggestion source cancelled")
                        }
                        throw failure
                    }
                    reportSuggestionFailure(interaction, failure)
                    return
                }
            if (activeSuggestionInteraction !== interaction || !interaction.isActive) return
            interaction.attachFeedback(source.feedbackHandler)
            if (sharedSuggestionPopupEnabled != null && provider === shellSuggestionProvider) {
                val inlineFeedback =
                    SwingShellSuggestionFeedbackHandler { event ->
                        try {
                            if (event.kind == SwingShellSuggestionFeedbackKind.DISMISSED) {
                                suggestionScheduler?.onInvalidated(dismissed = true)
                                if (activeSuggestionInteraction === interaction && !currentShellSuggestionState().visible) {
                                    hideShellSuggestions()
                                }
                            }
                        } finally {
                            source.feedbackHandler.onSuggestionFeedback(event)
                        }
                    }
                sharedSuggestionPresentation?.close()
                sharedSuggestionPresentation =
                    SharedShellSuggestionPresentation(
                        interaction,
                        presentInline = { candidate ->
                            settings.inlineShellSuggestionsEnabled &&
                                suggestionScheduler?.isDismissed(interaction.request.commandText) != true &&
                                inlineRequests.publishShared(interaction.request, candidate, inlineFeedback)
                        },
                        hideInline = { inlineRequests.close() },
                        popupEnabled = {
                            sharedSuggestionPopupEnabled == true &&
                                (
                                    !activeSuggestionIsAutomatic ||
                                        settings.shellSuggestionsEnabled &&
                                        !automaticSuggestionsSuppressed &&
                                        !inlineCompositionActive
                                )
                        },
                    )
            }
            val publications = source.suggestions.flowOn(suggestionDispatcher ?: Dispatchers.Default).conflate()
            scope.launch {
                try {
                    if (requiresConfirmation) {
                        val confirmed =
                            if (sessionEditContext != null) {
                                bound?.confirmCommandEdit(sessionEditContext) == true
                            } else {
                                bound?.requestShellCompletions(interaction.request.commandText, interaction.request.cursorOffset) != null
                            }
                        if (!confirmed) {
                            if (activeSuggestionInteraction === interaction) {
                                cancelAndHideShellSuggestionsOnEdt(
                                    "Shell could not confirm suggestion input",
                                    SwingShellSuggestionCloseReason.INVALIDATED,
                                )
                            }
                            return@launch
                        }
                    }
                    ensureActive()
                    if (activeSuggestionInteraction !== interaction || !interaction.validateContext()) return@launch
                    publications.collect { suggestions ->
                        this@launch.ensureActive()
                        if (activeSuggestionInteraction === interaction && interaction.isActive) {
                            val shared = sharedSuggestionPresentation?.takeIf { it.interaction === interaction }
                            if (shared != null) shared.publish(suggestions) else interaction.publish(suggestions)
                        }
                    }
                    if (activeSuggestionInteraction === interaction &&
                        interaction.snapshot.suggestions.isEmpty() &&
                        sharedSuggestionPresentation?.hasSuggestions != true
                    ) {
                        cancelAndHideShellSuggestionsOnEdt("Shell suggestion source completed empty")
                    }
                } catch (cancellation: CancellationException) {
                    if (activeSuggestionInteraction === interaction) {
                        cancelAndHideShellSuggestionsOnEdt("Shell suggestion provider cancelled")
                    }
                    throw cancellation
                } catch (failure: Exception) {
                    ensureActive()
                    reportSuggestionFailure(interaction, failure)
                } finally {
                    if (!interaction.isActive && activeSuggestionInteraction == null && session === bound) {
                        suggestionScheduler?.onRequestFinished()
                    }
                }
            }
        }

        /**
         * Captures a host command line, mounts the standard popup, and queries the configured provider.
         * Calls on the EDT take effect immediately; other calls dispatch asynchronously.
         * Automatic requests respect the automatic-popup setting; explicit requests respect the master switch.
         */
        @JvmOverloads
        @ExperimentalShellSuggestionsApi
        public fun requestShellSuggestions(
            commandText: String,
            cursorOffset: Int,
            anchorColumn: Int,
            anchorRow: Int,
            trigger: SwingShellSuggestionTrigger = SwingShellSuggestionTrigger.AUTOMATIC,
            editTarget: SwingShellSuggestionEditTarget? = null,
        ) {
            require(anchorColumn >= 0 && anchorRow >= 0) { "suggestion anchor must be nonnegative" }
            val request = SwingShellSuggestionRequest(commandText, cursorOffset)
            runOnEdt {
                val provider = shellSuggestionProvider ?: return@runOnEdt
                val interaction = beginShellSuggestionInteraction(request, trigger, editTarget = editTarget) ?: return@runOnEdt
                presentShellSuggestions(interaction, anchorColumn, anchorRow)
                requestShellSuggestions(interaction, provider)
            }
        }

        /** Queries and presents the bound session's active command line using the configured provider. */
        @JvmOverloads
        @ExperimentalShellSuggestionsApi
        public fun requestActiveShellSuggestions(
            trigger: SwingShellSuggestionTrigger = SwingShellSuggestionTrigger.EXPLICIT,
            editTarget: SwingShellSuggestionEditTarget? = null,
        ) {
            runOnEdt {
                val provider = shellSuggestionProvider ?: return@runOnEdt
                val interaction = beginActiveShellSuggestionInteraction(trigger, editTarget = editTarget) ?: return@runOnEdt
                presentShellSuggestions(interaction)
                requestShellSuggestions(interaction, provider)
            }
        }

        /**
         * Hides the shell suggestion popup.
         *
         * This method may be called from any thread; component state is updated
         * asynchronously on the EDT.
         */
        @ExperimentalShellSuggestionsApi
        public fun hideShellSuggestions() {
            runOnEdt {
                popupCompletionCommand = null
                cleanupSwingResources(
                    { cancelAndHideShellSuggestionsOnEdt("Shell suggestions hidden") },
                    inlineRequests::refreshPresentation,
                )
            }
        }

        /** Registers an EDT callback for shell-bound input invalidation. */
        @ExperimentalShellSuggestionsApi
        public fun addShellSuggestionInvalidationListener(listener: SwingShellSuggestionInvalidationListener) {
            suggestionInvalidationListeners += listener
        }

        /** Removes a callback previously registered with [addShellSuggestionInvalidationListener]. */
        @ExperimentalShellSuggestionsApi
        public fun removeShellSuggestionInvalidationListener(listener: SwingShellSuggestionInvalidationListener) {
            suggestionInvalidationListeners -= listener
        }

        /** Registers an EDT callback for automatic-suggestion eligibility changes. */
        @ExperimentalShellSuggestionsApi
        public fun addShellSuggestionEligibilityListener(listener: SwingShellSuggestionEligibilityListener) {
            suggestionEligibilityListeners += listener
        }

        /** Removes a callback previously registered with [addShellSuggestionEligibilityListener]. */
        @ExperimentalShellSuggestionsApi
        public fun removeShellSuggestionEligibilityListener(listener: SwingShellSuggestionEligibilityListener) {
            suggestionEligibilityListeners -= listener
        }

        /**
         * Returns whether automatic suggestions are enabled at the live viewport.
         *
         * This method is safe to call from any thread and returns the last state
         * published by the EDT without blocking it.
         */
        @ExperimentalShellSuggestionsApi
        public fun isAutomaticShellSuggestionEligible(): Boolean = automaticSuggestionEligible.get()

        /**
         * Returns the current shell suggestion popup state.
         *
         * This state is owned by Swing and must be read on the Event Dispatch
         * Thread, like the other synchronous component interaction methods.
         *
         * @return immutable shell suggestion state snapshot.
         */
        @ExperimentalShellSuggestionsApi
        public fun currentShellSuggestionState(): SwingShellSuggestionState {
            check(SwingUtilities.isEventDispatchThread()) { "shell suggestion state must be read on the EDT" }
            return shellSuggestionController?.state() ?: SwingShellSuggestionState.EMPTY
        }

        private fun applySettingsToSession(
            session: TerminalSession,
            settings: SwingSettings,
            onComplete: (Throwable?) -> Unit = mutationFailureHandler,
        ) {
            val state = sessionSettings
            // Paste admission remains independent of a blocked graphics decode.
            session.setPasteControlPolicy(settings.pasteControlPolicy)
            if (state.pendingRequests == 0 && state.matches(settings)) {
                onComplete(null)
                return
            }
            val binding = bindingIdentity
            state.pendingRequests++
            try {
                sessionMutations.submit(session, binding::get, apply = {
                    state.apply(session, settings)
                    null
                }, complete = { failure ->
                    state.pendingRequests--
                    onComplete(
                        failure ?: if (session.isClosed) CancellationException("Terminal session closed during settings reload") else null,
                    )
                })
            } catch (failure: Throwable) {
                state.pendingRequests--
                throw failure
            }
        }

        private fun reportSessionMutationFailure(failure: Throwable?) {
            if (failure == null || failure is CancellationException) return
            System.getLogger(SwingTerminal::class.java.name).log(System.Logger.Level.WARNING, "Terminal view mutation failed", failure)
        }

        private fun handleScrollbarOverlayPressed(event: MouseEvent): Boolean {
            if (!hostServices.scrollbarOverlayEnabled) return false
            if (!isInScrollbarOverlayGutter(event)) return false
            if (!SwingUtilities.isLeftMouseButton(event)) {
                event.consume()
                return true
            }
            val handled =
                scrollbarOverlay.handlePressed(
                    x = event.x,
                    y = event.y,
                    settings = settings,
                    activeBuffer = renderCache.activeBuffer,
                    componentWidth = width,
                    componentHeight = height,
                    state = viewportController.viewportStateSnapshot(),
                ) { scrollbackOffset, valueIsAdjusting ->
                    scrollFromScrollbar(scrollbackOffset, valueIsAdjusting)
                }
            if (!handled) return false
            requestFocusInWindow()
            event.consume()
            repaint()
            return true
        }

        private fun handleScrollbarOverlayDragged(event: MouseEvent): Boolean {
            if (!hostServices.scrollbarOverlayEnabled) return false
            val handled =
                scrollbarOverlay.handleDragged(
                    y = event.y,
                    settings = settings,
                    activeBuffer = renderCache.activeBuffer,
                    componentHeight = height,
                    state = viewportController.viewportStateSnapshot(),
                ) { scrollbackOffset, valueIsAdjusting ->
                    scrollFromScrollbar(scrollbackOffset, valueIsAdjusting)
                }
            if (!handled) return false
            event.consume()
            repaint()
            return true
        }

        private fun isInScrollbarOverlayGutter(event: MouseEvent): Boolean =
            hostServices.scrollbarOverlayEnabled &&
                scrollbarOverlay.containsGutter(
                    settings = settings,
                    activeBuffer = renderCache.activeBuffer,
                    componentWidth = width,
                    componentHeight = height,
                    x = event.x,
                    y = event.y,
                )

        private fun handleScrollbarOverlayReleased(event: MouseEvent): Boolean {
            if (!hostServices.scrollbarOverlayEnabled) return false
            val handled =
                scrollbarOverlay.handleReleased(
                    y = event.y,
                    settings = settings,
                    activeBuffer = renderCache.activeBuffer,
                    componentHeight = height,
                    state = viewportController.viewportStateSnapshot(),
                ) { scrollbackOffset, valueIsAdjusting ->
                    scrollFromScrollbar(scrollbackOffset, valueIsAdjusting)
                }
            if (!handled) return false
            event.consume()
            repaint()
            return true
        }

        /**
         * Copies the current terminal text selection to the host clipboard.
         *
         * Extraction and system clipboard access run on workers. Host suspend callbacks start on the EDT. Off-EDT callers
         * wait only for request admission. A newer copy supersedes an unfinished copy.
         * Selection changes, unbinding and disposal cancel pending work;
         * a native write already entered cannot be undone.
         *
         * @return `true` if a selection copy was accepted, `false` otherwise.
         */
        public fun copySelectionToClipboard(): Boolean {
            if (!SwingUtilities.isEventDispatchThread()) {
                var copied = false
                SwingUtilities.invokeAndWait { copied = copySelectionToClipboard() }
                return copied
            }
            if (disposed || session == null || selectionController.currentRange() == null) return false
            startCopy(selectionController.currentRange()) { selectedTextAsync() }
            return true
        }

        /**
         * Writes host-approved text to the configured clipboard service.
         *
         * This is intended for host-owned workflows where policy has already
         * allowed a non-selection clipboard write, such as OSC 52 handling.
         * Call on the EDT; disposed and unbound components do not invoke the handler.
         *
         * @param text text to place on the host clipboard.
         * @return `true` when the asynchronous write was accepted; failures are logged.
         * @throws IllegalStateException if called outside the EDT.
         */
        public fun copyTextToClipboard(text: String): Boolean {
            check(SwingUtilities.isEventDispatchThread()) { "Clipboard writes require the EDT" }
            if (disposed || session == null) return false
            startCopy { text }
            return true
        }

        /**
         * Pastes text from the host clipboard into the active terminal session.
         *
         * Call on the EDT. A negotiated Kitty paste event uses the session's MIME clipboard provider.
         * Otherwise the text clipboard operation starts on the EDT and native access runs on a worker.
         * A pending text read rejects additional text paste requests.
         * Unbound and closed sessions do not read the clipboard. Unbind/dispose cancels pending
         * work, and a closed or replaced binding never receives the result. Failures are logged.
         *
         * @return `true` when the action was accepted. Empty or unavailable text and denied consent can leave it without output.
         */
        public fun pasteClipboardText(): Boolean = pasteFromClipboardOnEdt(SwingPasteSource.CLIPBOARD)

        private fun pasteFromClipboardOnEdt(source: SwingPasteSource): Boolean {
            if (!SwingUtilities.isEventDispatchThread() || disposed) return false
            val boundSession = session?.takeUnless { it.isClosed } ?: return false
            if (requestClipboardPaste(boundSession, source)) return true
            val identity = bindingIdentity
            // Repeated paste gestures do not build an unbounded queue behind a blocked native read.
            if (pasteJob?.isActive == true) return false
            pasteJob =
                componentScope.launch {
                    try {
                        val text =
                            when (source) {
                                SwingPasteSource.CLIPBOARD -> hostServices.clipboardHandler.readTextAsync()
                                SwingPasteSource.PRIMARY_SELECTION -> hostServices.clipboardHandler.readPrimarySelectionTextAsync()
                            } ?: return@launch
                        ensureActive()
                        pasteTextOnEdt(text, boundSession, identity)
                    } catch (cancelled: CancellationException) {
                        throw cancelled
                    } catch (failure: Exception) {
                        System.getLogger(SwingTerminal::class.java.name).log(System.Logger.Level.WARNING, "Terminal paste failed", failure)
                    }
                }
            return true
        }

        private fun requestClipboardPaste(
            session: TerminalSession,
            source: SwingPasteSource,
        ): Boolean {
            val scope = clipboardPasteScope ?: session.createClipboardPasteScope().also { clipboardPasteScope = it }
            return scope.requestPaste(primary = source == SwingPasteSource.PRIMARY_SELECTION)
        }

        private fun closeClipboardPasteScope() {
            val scope = clipboardPasteScope
            clipboardPasteScope = null
            scope?.close()
        }

        private fun handleMiddleClickPasteOnEdt(event: MouseEvent) {
            if (!SwingUtilities.isEventDispatchThread() || disposed) return
            val handler = hostServices.middleClickPasteHandler
            val source = settings.middleClickPasteSource
            if (handler == null) {
                pasteFromClipboardOnEdt(source)
                return
            }
            val boundSession = session?.takeUnless { it.isClosed } ?: return
            if (requestClipboardPaste(boundSession, source)) return
            val identity = bindingIdentity
            val request =
                SwingTerminalMiddleClickPasteRequest(this, source, event.x, event.y, event.isShiftDown) { text ->
                    bindingIdentity === identity && pasteText(text)
                }
            var delivered = false
            try {
                handler.handlePaste(request)
                delivered = true
            } finally {
                if (!delivered) request.cancel()
            }
        }

        /**
         * Pastes supplied [text] into the active terminal session without reading the clipboard.
         *
         * Call on the EDT. Hosts may read the clipboard off-thread, then verify their intended
         * session is still bound on the EDT before calling this method. The session's normal
         * paste policies, mode snapshot, ordering, and bounded admission apply.
         *
         * Nonempty input invalidates shell suggestions before admission. Invalidation callbacks
         * run synchronously and propagate their failures; if they change or remove the bound
         * session, rebind even the same session, or close it, no paste is submitted.
         *
         * @param text host-supplied paste text.
         * @return `true` when the bound session admits the paste, `false` for empty input,
         *   unavailable sessions, calls outside the EDT, or rejected admission.
         *   Admission does not promise transport completion.
         */
        public fun pasteText(text: String): Boolean {
            if (!SwingUtilities.isEventDispatchThread() || disposed || text.isEmpty()) return false
            val boundSession = session?.takeUnless { it.isClosed } ?: return false
            return pasteTextOnEdt(text, boundSession, bindingIdentity)
        }

        private fun pasteTextOnEdt(
            text: String,
            boundSession: TerminalSession,
            identity: Any,
        ): Boolean {
            if (text.isEmpty() || !isCurrentPasteBinding(boundSession, identity)) return false
            automaticSuggestionsSuppressed = text.any { it == '\r' || it == '\n' }
            invalidateShellSuggestionsOnEdt()
            if (!isCurrentPasteBinding(boundSession, identity) ||
                boundSession.submitInput(TerminalPasteEvent(text)) != TerminalInputAdmission.ACCEPTED
            ) {
                return false
            }
            scrollViewportToOnEdt(0)
            return true
        }

        private fun isCurrentPasteBinding(
            boundSession: TerminalSession,
            identity: Any,
        ): Boolean = !disposed && session === boundSession && bindingIdentity === identity && !boundSession.isClosed

        private fun getOrCreateShellSuggestionController(): SwingShellSuggestionController =
            shellSuggestionController ?: SwingShellSuggestionController(
                object : SwingShellSuggestionHost {
                    override val settings: SwingSettings get() = this@SwingTerminal.settings
                    override val suggestionKeymap get() = this@SwingTerminal.suggestionKeymap

                    override fun revalidate() = this@SwingTerminal.revalidate()

                    override fun repaint() {
                        inlineRequests.refreshPresentation()
                        this@SwingTerminal.repaint()
                    }

                    override fun requestFocusInWindow(): Boolean = this@SwingTerminal.requestFocusInWindow()
                },
                hostServices.shellSuggestionViewFactory,
                CoroutineScope(componentScope.coroutineContext + (suggestionDispatcher ?: uiCoroutineDispatcher)),
            ).also {
                shellSuggestionController = it
                it.popup.isVisible = false
                add(it.popup)
            }

        private fun reportSuggestionFailure(
            interaction: SwingShellSuggestionInteraction,
            failure: Exception,
        ) {
            if (activeSuggestionInteraction !== interaction || !interaction.validateContext()) return
            cancelAndHideShellSuggestionsOnEdt("Shell suggestion provider failed", SwingShellSuggestionCloseReason.FAILED)
            try {
                suggestionFailureHandler.onSuggestionFailure(interaction.request, failure)
            } catch (cancellation: CancellationException) {
                throw cancellation
            } catch (callbackFailure: Exception) {
                System.getLogger(SwingTerminal::class.java.name).log(
                    System.Logger.Level.WARNING,
                    "Shell suggestion failure handler failed",
                    callbackFailure,
                )
            }
        }

        private fun prepareShellSuggestionRequestOnEdt(automatic: Boolean): Boolean {
            if (disposed || !settings.smartSuggestionsEnabled || !isLiveViewportOnEdt()) {
                cancelAndHideShellSuggestionsOnEdt("Shell suggestions are unavailable")
                return false
            }
            return !automatic || automaticSharedSuggestionsEnabled()
        }

        private fun automaticSharedSuggestionsEnabled(): Boolean =
            if (sharedSuggestionPopupEnabled == null) {
                settings.shellSuggestionsEnabled
            } else {
                sharedSuggestionPopupEnabled == true && settings.shellSuggestionsEnabled || settings.inlineShellSuggestionsEnabled
            }

        /**
         * Requests a foreground-program screen clear/redraw.
         *
         * This sends Ctrl+L through the terminal input encoder. It deliberately
         * does not mutate the render buffer directly, because clearing the
         * emulator display behind the PTY would desynchronize shells and TUIs
         * from their cursor and prompt model.
         * Accepted requests immediately return to the live viewport.
         *
         * @return `true` when a bound session accepted the input request.
         */
        public fun clearScreen(): Boolean {
            if (!SwingUtilities.isEventDispatchThread()) return false
            val boundSession = session ?: return false
            selectionController.clearSelection()
            searchController.clear()
            automaticSuggestionsSuppressed = true
            invalidateShellSuggestionsOnEdt()
            if (boundSession.submitInput(CLEAR_SCREEN_KEY_EVENT) != TerminalInputAdmission.ACCEPTED) return false
            scrollViewportToOnEdt(0)
            return true
        }

        private fun observePopupCompletion(bound: TerminalSession) {
            val command = popupCompletionCommand ?: return
            val observation =
                componentScope.launch(start = CoroutineStart.LAZY) {
                    var expected: TerminalCommandEditContext? = null
                    try {
                        bound.commandEditChanges.collect {
                            val current = expected
                            if (current == null) {
                                // Wait for the accepted command's echo. This token only tracks
                                // browsing lifetime; it never admits a suggestion edit.
                                if (bound.activeShellCommandLine()?.commandText == command) expected = bound.captureCommandEdit()
                            } else if (!bound.isCommandEditCurrent(current)) {
                                popupCompletionCommand = null
                                inlineRequests.refreshPresentation()
                            }
                        }
                    } finally {
                        expected?.cancel()
                    }
                }
            popupCompletionObservation = observation
            observation.start()
        }

        private fun invalidateShellSuggestionsOnEdt(retainPresentation: Boolean = false) {
            popupCompletionCommand = null
            clearInlineShellSuggestion()
            cancelAndHideShellSuggestionsOnEdt("Shell suggestions invalidated by input", retainPresentation = retainPresentation)
            suggestionScheduler?.onInvalidated()
            inlineSuggestionScheduler?.onInvalidated()
            suggestionInvalidationListeners.forEach { listener ->
                listener.onShellSuggestionsInvalidated()
            }
        }

        private fun handleContextMenuMouseEvent(
            event: MouseEvent,
            forcedByShift: Boolean,
        ): Boolean {
            val request =
                SwingTerminalContextMenuRequest(
                    terminal = this,
                    x = event.x,
                    y = event.y,
                    forcedByShift = forcedByShift,
                    hyperlink = contextHyperlinkAt(event),
                    triggerEvent = event,
                )
            return hostServices.contextMenuHandler.handleContextMenu(request)
        }

        private fun contextHyperlinkAt(event: MouseEvent): SwingTerminalContextHyperlink? {
            val hyperlinkId = hyperlinkController.hyperlinkIdAt(event)
            if (hyperlinkId == NO_HYPERLINK_ID) return null
            val detected = hyperlinkDiscoveryController.discoveredHyperlink(hyperlinkId, renderCache)
            val uri = if (hyperlinkId > 0) session?.hyperlinkUri(hyperlinkId) else detected?.uri
            val openAction: () -> Boolean =
                if (hyperlinkId > 0) {
                    if (uri == null) return null
                    val identity = bindingIdentity
                    { bindingIdentity === identity && activateHyperlink(uri) }
                } else {
                    val action = detected?.action ?: return null
                    val activate: () -> Boolean = {
                        action.open(event).also { opened ->
                            if (opened) hyperlinkDiscoveryController.markFollowed(hyperlinkId, renderCache)
                        }
                    }
                    activate
                }
            return SwingTerminalContextHyperlink(
                uri = uri,
                openAction = openAction,
                copyUriAction = {
                    uri != null && copyTextToClipboard(uri)
                },
                providerAction = detected?.action,
            )
        }

        private fun isHyperlinkResolvable(hyperlinkId: Int): Boolean {
            if (hyperlinkId == NO_HYPERLINK_ID) return false
            if (hyperlinkId > 0) return session?.hyperlinkUri(hyperlinkId) != null
            return hyperlinkDiscoveryController.isDiscoveredHyperlinkResolvable(hyperlinkId, renderCache)
        }

        private fun openHyperlink(
            hyperlinkId: Int,
            event: MouseEvent? = null,
        ): Boolean {
            if (hyperlinkId == NO_HYPERLINK_ID) return false
            if (hyperlinkId > 0) {
                val uri = session?.hyperlinkUri(hyperlinkId) ?: return false
                return activateHyperlink(uri)
            }
            return hyperlinkDiscoveryController.openDiscoveredHyperlink(hyperlinkId, renderCache, event)
        }

        private fun activateHyperlink(uri: String): Boolean {
            if (disposed || session == null || hyperlinkJob?.isActive == true) return false
            hyperlinkJob =
                componentScope.launch {
                    try {
                        hostServices.hyperlinkHandler.openHyperlinkAsync(uri)
                    } catch (cancelled: CancellationException) {
                        throw cancelled
                    } catch (failure: Exception) {
                        System
                            .getLogger(
                                SwingTerminal::class.java.name,
                            ).log(System.Logger.Level.WARNING, "Terminal hyperlink activation failed", failure)
                    }
                }
            return true
        }

        private fun cellAt(
            x: Int,
            y: Int,
            cache: TerminalRenderCache,
        ): Long {
            val visualCell = visualCellAt(x, y, cache)
            val column = (visualCell ushr 32).toInt()
            val row = visualCell.toInt()
            val logicalColumn = visualGeometry.bidiLayout.row(cache, row)?.logicalColumn(column) ?: column
            return packCell(logicalColumn, row)
        }

        private fun visualCellAt(
            x: Int,
            y: Int,
            cache: TerminalRenderCache,
        ): Long {
            updateChromeLayout()
            val paddingLeft = chrome.left(settings, cache.activeBuffer)
            val paddingTop = chrome.top(settings, cache.activeBuffer)
            val column = ((x - paddingLeft) / metrics.cellWidth).coerceIn(0, cache.columns - 1)
            val row =
                if (cache === renderCache && visualGeometry.rowCount == cache.rows) {
                    visualGeometry.rowAtComponentY(y, paddingTop)
                } else {
                    ((y - paddingTop) / metrics.cellHeight).coerceIn(0, cache.rows - 1)
                }
            return packCell(column, row)
        }

        private fun repaintHyperlinkSpan(
            startRow: Int,
            startColumn: Int,
            endRow: Int,
            endColumn: Int,
        ) {
            if (startRow !in 0..endRow || renderCache.rows <= 0 || renderCache.columns <= 0) return
            val firstRow = startRow.coerceAtLeast(0)
            val lastRow = endRow.coerceAtMost(renderCache.rows - 1)
            if (firstRow > lastRow) return

            val paddingLeft = chrome.left(settings, renderCache.activeBuffer)
            val paddingTop = chrome.top(settings, renderCache.activeBuffer)
            val contentOriginY = if (visualGeometry.rowCount == renderCache.rows) visualGeometry.contentOriginY else 0.0
            var row = firstRow
            while (row <= lastRow) {
                val rowStartColumn = if (row == startRow) startColumn else 0
                val rowEndColumn = if (row == endRow) endColumn else renderCache.columns
                val clampedStartColumn = rowStartColumn.coerceIn(0, renderCache.columns)
                val clampedEndColumn = rowEndColumn.coerceIn(0, renderCache.columns)
                if (clampedEndColumn > clampedStartColumn) {
                    val bidi = visualGeometry.bidiLayout.row(renderCache, row)
                    val yTop = paddingTop + contentOriginY + visualGeometry.rowTop(row)
                    val y = floor(yTop).toInt()
                    val repaintHeight = ceil(yTop + metrics.cellHeight).toInt() - y
                    forEachVisualCellSpan(bidi, clampedStartColumn, clampedEndColumn) { visualStart, visualEnd ->
                        repaint(
                            paddingLeft + visualStart * metrics.cellWidth,
                            y,
                            (visualEnd - visualStart) * metrics.cellWidth,
                            repaintHeight,
                        )
                    }
                }
                row++
            }
        }

        private fun terminalPixelYAt(
            y: Int,
            cache: TerminalRenderCache,
        ): Int {
            val paddingTop = chrome.top(settings, cache.activeBuffer)
            if (cache === renderCache && visualGeometry.rowCount == cache.rows) {
                return visualGeometry.terminalPixelYAtComponentY(y, paddingTop)
            }
            val localY = y - paddingTop
            return localY.coerceIn(0, maxOf(0, cache.rows * metrics.cellHeight - 1))
        }

        private fun scrollToAbsoluteRowOnEdt(
            row: Long,
            center: Boolean,
        ): Boolean {
            val dividers = viewportController.promptDividers
            val centerRows = if (center) visibleGridRows() / 2 else 0
            if (dividers != null) {
                val offset =
                    (dividers.liveOrigin - dividers.rowBoundary(row) + centerRows)
                        .coerceIn(0, dividers.scrollRange.toLong())
                return viewportController.scrollTo(offset.toDouble(), dividers.scrollRange)
            }
            val offset = renderCache.discardedCount + renderCache.historySize + centerRows - row
            return scrollViewportToOnEdt(offset.coerceIn(0, renderCache.historySize.toLong()).toInt())
        }

        private fun scrollViewportToOnEdt(
            offsetRows: Int,
            historySize: Int = renderCache.historySize,
        ): Boolean {
            val dividers = viewportController.promptDividers
            if (dividers != null) {
                val target =
                    if (offsetRows == 0) {
                        0
                    } else {
                        dividers.visualOffsetForRow(
                            renderCache.discardedCount + historySize - offsetRows.coerceIn(0, historySize),
                        )
                    }
                return viewportController.scrollTo(target.toDouble(), dividers.scrollRange)
            }
            val targetRow = offsetRows.coerceIn(0, historySize)
            return viewportController.scrollTo(targetRow.toDouble(), historySize)
        }

        private fun handleViewportScrollOnEdt(
            renderMappingChanged: Boolean,
            scrollComplete: Boolean,
        ) {
            popupCompletionCommand = null
            clearInlineShellSuggestion()
            viewportInteractionRevision++
            val boundSession = session
            if (boundSession != null && pendingGeometryRequests > 0) {
                viewportController.finishScroll()
                synchronized(resizePublicationLock) {
                    resizeAnchorBinding = bindingIdentity
                    resizeAnchorOffset = viewportController.requestedOffset
                    resizeAnchorLineId = 0L
                    resizeAnchorRevision = viewportInteractionRevision
                    if (resizeAnchorOffset > 0) boundSession.readRenderFrame(resizeAnchorOffset, 1, resizeAnchorConsumer)
                }
            }
            if (boundSession != null && renderMappingChanged) {
                requestRenderFromSession(boundSession)
            }
            updateVisualViewportGeometry()
            repaint()
            publishViewportState(
                renderCache.historySize,
                notifyListener = scrollComplete,
                notifyPrimitiveListener = !scrollComplete,
            )
        }

        /** Returns whether the shared blink visibility changed; callers own pixel invalidation. */
        private fun resetCursorBlinkOnEdt(): Boolean {
            val wasVisible = cursorBlinkVisible
            cursorBlinkVisible = true
            if (settings.cursorBlinkMillis > 0) {
                cursorTimer.restart()
            }
            return !wasVisible
        }

        private fun configureCursorTimerOnEdt() {
            cursorTimer.delay = cursorTimerDelay(settings)
            cursorTimer.initialDelay = cursorTimer.delay
            cursorBlinkVisible = true
            if (isDisplayable && settings.cursorBlinkMillis > 0) {
                cursorTimer.restart()
            } else {
                cursorTimer.stop()
            }
        }

        private fun configureVisualBellOnEdt() {
            visualBellController.configure(
                enabled = settings.visualBellEnabled,
                colorArgb = settings.visualBellColor,
                durationMillis = settings.visualBellDurationMillis,
                edgeThicknessPixels = settings.visualBellEdgeThicknessPixels,
            )
        }

        private fun resetScrollbackState() {
            viewportController.reset()
        }

        private fun publishViewportState(
            historySize: Int,
            notifyListener: Boolean = true,
            notifyPrimitiveListener: Boolean = false,
        ) {
            viewportController.publishViewportState(
                historySize = historySize,
                visibleRows = visibleGridRows(),
                renderRows = visibleRenderRows(),
                viewportHeightPixels = viewportController.viewportPixelHeight(settings, height, renderCache.activeBuffer),
                contentHeightPixels = visualContentHeightPixels(),
            )
            val eligibilityChanged = applyAutomaticSuggestionEligibilityOnEdt()
            val eligibilityRevision = automaticSuggestionEligibilityRevision
            var failure: Throwable? = null
            try {
                viewportController.notifyViewportListener(notifyListener, notifyPrimitiveListener)
            } catch (next: Throwable) {
                failure = next
            }
            try {
                notifyAutomaticSuggestionEligibilityOnEdt(eligibilityChanged, eligibilityRevision)
            } catch (next: Throwable) {
                failure = preserveSwingFailure(failure, next)
            }
            failure?.let { throw it }
        }

        private fun updateAutomaticSuggestionEligibilityOnEdt() {
            updateInlineSuggestionEligibilityOnEdt()
            val changed = applyAutomaticSuggestionEligibilityOnEdt()
            notifyAutomaticSuggestionEligibilityOnEdt(changed, automaticSuggestionEligibilityRevision)
        }

        private fun applyAutomaticSuggestionEligibilityOnEdt(): Boolean {
            val eligible = !disposed && settings.smartSuggestionsEnabled && isLiveViewportOnEdt() && automaticSharedSuggestionsEnabled()
            if (automaticSuggestionEligible.getAndSet(eligible) == eligible) return false
            automaticSuggestionEligibilityRevision++
            return true
        }

        private fun notifyAutomaticSuggestionEligibilityOnEdt(
            changed: Boolean,
            revision: Long,
        ) {
            if (revision != automaticSuggestionEligibilityRevision) return
            updateInlineSuggestionEligibilityOnEdt()
            val liveViewport = isLiveViewportOnEdt()
            var failure: Throwable? = null
            if (!settings.smartSuggestionsEnabled ||
                !liveViewport ||
                !automaticSharedSuggestionsEnabled() &&
                (activeSuggestionIsAutomatic || shellSuggestionController?.isRefreshing == true)
            ) {
                try {
                    cancelAndHideShellSuggestionsOnEdt(
                        if (liveViewport) "Automatic suggestions disabled by settings" else "Viewport left live output",
                    )
                } catch (next: Throwable) {
                    failure = next
                }
            }
            if (changed && revision == automaticSuggestionEligibilityRevision) {
                val eligible = automaticSuggestionEligible.get()
                try {
                    suggestionScheduler?.onEligibilityChanged(eligible)
                } catch (next: Throwable) {
                    failure = preserveSwingFailure(failure, next)
                }
                try {
                    for (listener in suggestionEligibilityListeners) {
                        if (revision != automaticSuggestionEligibilityRevision) break
                        listener.onAutomaticShellSuggestionEligibilityChanged(eligible)
                    }
                } catch (next: Throwable) {
                    failure = preserveSwingFailure(failure, next)
                }
            }
            failure?.let { throw it }
        }

        private fun isLiveViewportOnEdt(): Boolean = viewportController.preciseOffset == 0.0

        private fun cancelAndHideShellSuggestionsOnEdt(
            reason: String,
            closeReason: SwingShellSuggestionCloseReason = SwingShellSuggestionCloseReason.CANCELLED,
            retainPresentation: Boolean = false,
            contextInvalidated: Boolean = false,
        ) {
            val revision = ++suggestionRevision
            val interaction = activeSuggestionInteraction
            sharedSuggestionPresentation?.close()
            sharedSuggestionPresentation = null
            if (closeReason == SwingShellSuggestionCloseReason.FAILED) inlineRequests.close()
            val scope = suggestionScope
            val target = activeSuggestionTarget
            val refreshContext =
                closeReason == SwingShellSuggestionCloseReason.INVALIDATED &&
                    activeSuggestionIsAutomatic &&
                    (contextInvalidated || interaction?.contextIsCurrent?.invoke() == false)
            val retain =
                retainPresentation &&
                    target == null &&
                    shellSuggestionProvider != null &&
                    (activeSuggestionIsAutomatic || shellSuggestionController?.isRefreshing == true) &&
                    terminalFocused &&
                    isAutomaticShellSuggestionEligible()
            if (retain) shellSuggestionController?.retainPresentation()
            activeSuggestionInteraction = null
            suggestionScope = null
            activeSuggestionIsAutomatic = false
            activeSuggestionTarget = null
            scope?.cancel(CancellationException(reason))
            cleanupSwingResources(
                { interaction?.close(closeReason) },
                { if (suggestionRevision == revision && !retain) shellSuggestionController?.hide() },
                { hideCapturedSuggestionTarget(target, revision) },
                { if (suggestionRevision == revision && refreshContext) suggestionScheduler?.refresh() },
            )
        }

        private fun hideCapturedSuggestionTarget(
            target: SwingShellSuggestionTarget?,
            revision: Long,
        ) {
            if (suggestionRevision == revision || activeSuggestionTarget !== target) target?.hideSuggestions()
        }

        /**
         * Returns the component size in pixels for the requested grid and screen.
         *
         * Must be called on the EDT because it reads the current settings and
         * font metrics. Primary-screen chrome is the default for initial sizing.
         *
         * Both dimensions must be positive. The complete size must fit the integer pixel range.
         *
         * @throws IllegalArgumentException if a dimension or the complete size is out of range.
         * @throws IllegalStateException if called outside the EDT.
         * @param columns requested number of terminal columns.
         * @param rows requested number of terminal rows.
         * @param activeBuffer screen whose chrome insets should be included.
         * @return a new caller-owned dimension containing pixel width and height.
         */
        @JvmOverloads
        public fun preferredGridSize(
            columns: Int,
            rows: Int,
            activeBuffer: TerminalRenderBufferKind = TerminalRenderBufferKind.PRIMARY,
        ): Dimension {
            check(SwingUtilities.isEventDispatchThread()) { "Preferred grid sizing requires the EDT" }
            return Dimension(
                gridPixelExtent(columns, metrics.cellWidth, chrome.horizontalInset(settings, activeBuffer)),
                gridPixelExtent(rows, metrics.cellHeight, chrome.verticalInset(settings, activeBuffer)),
            )
        }

        private data class SessionGrid(
            val columns: Int,
            val rows: Int,
            val metadataAvailable: Boolean,
        )

        private fun computeVisibleResizeTargetOnEdt(): ViewportResizeTarget? {
            if (disposed) return null
            val bound = session ?: return null
            val binding = bindingIdentity
            if (!binding.get()) return null
            if (!isVisible) return null
            if (width <= 0 || height <= 0) return null
            val grid =
                viewportController.visibleGridSizeOnEdt(
                    settings,
                    metrics,
                    width,
                    height,
                    renderCache.activeBuffer,
                )
            val pixelWidth = gridPixelExtent(grid.width, metrics.cellWidth, 0)
            val pixelHeight = gridPixelExtent(grid.height, metrics.cellHeight, 0)
            return ViewportResizeTarget(
                binding = binding,
                settingsRevision = settingsReloadRevision,
                columns = grid.width,
                rows = grid.height,
                pixelWidth = pixelWidth,
                pixelHeight = pixelHeight,
            )
        }

        private fun readActualSessionGridOnEdt(bound: TerminalSession): SessionGrid? {
            var columns = 0
            var rows = 0
            var metadataAvailable = false
            var read = false
            try {
                bound.readRenderFrame { frame ->
                    columns = frame.terminalColumns
                    rows = frame.terminalRows
                    metadataAvailable = frame.bufferPhase != 0L
                    read = true
                }
            } catch (_: Exception) {
                return null
            }
            if (!read) return null
            return SessionGrid(columns, rows, metadataAvailable)
        }

        private sealed interface GeometryPreparation {
            data class Prepared(
                val boundSession: TerminalSession,
                val binding: AtomicBoolean,
                val settingsRevision: Long,
                val target: ViewportResizeTarget,
                val columns: Int,
                val rows: Int,
                val pixelWidth: Int,
                val pixelHeight: Int,
                val oldOffset: Int,
                val anchorLineId: Long,
            ) : GeometryPreparation

            data class NotRequested(val failure: Throwable?) : GeometryPreparation
        }

        private fun prepareGeometryRequestOnEdt(
            publishWhenUnchanged: Boolean,
            force: Boolean,
            initialBinding: Boolean,
        ): GeometryPreparation {
            val visibleGridSize =
                viewportController.visibleGridSizeOnEdt(
                    settings,
                    metrics,
                    width,
                    height,
                    renderCache.activeBuffer,
                )
            val boundSession = session
            val binding = bindingIdentity
            val settingsRevision = settingsReloadRevision
            if (boundSession == null || width <= 0 || height <= 0 || !isVisible) {
                if (publishWhenUnchanged) publishViewportState(renderCache.historySize)
                return GeometryPreparation.NotRequested(
                    if (boundSession == null || force) {
                        CancellationException("No visible terminal grid is bound")
                    } else {
                        null
                    },
                )
            }
            val columns = visibleGridSize.width
            val rows = visibleGridSize.height
            val pixelWidth = gridPixelExtent(columns, metrics.cellWidth, 0)
            val pixelHeight = gridPixelExtent(rows, metrics.cellHeight, 0)
            val gridChanged = columns != lastResizedColumns || rows != lastResizedRows
            if (!force &&
                !gridChanged &&
                pixelWidth == lastResizedPixelWidth &&
                pixelHeight == lastResizedPixelHeight
            ) {
                // A failed resize may leave the core grid different from the requested
                // lastResized metadata even when the bounds target is unchanged.
                val actual = readActualSessionGridOnEdt(boundSession)
                val actualDiffers =
                    actual != null &&
                        actual.metadataAvailable &&
                        (actual.columns != columns || actual.rows != rows)
                if (!actualDiffers) {
                    if (publishWhenUnchanged) publishViewportState(renderCache.historySize)
                    return GeometryPreparation.NotRequested(null)
                }
            }
            viewportController.finishScroll()
            publishViewportState(renderCache.historySize)
            if (session !== boundSession || bindingIdentity !== binding || !binding.get() || settingsRevision != settingsReloadRevision) {
                return GeometryPreparation.NotRequested(CancellationException("Terminal viewport request superseded"))
            }
            // Animation is finished above, so resize anchoring is always row-exact.
            val oldOffset = viewportController.requestedOffset
            val anchorRow = visualGeometry.firstFullyVisibleRow()
            val anchorLineId =
                if (viewportController.preciseOffset > 0.0 &&
                    anchorRow in 0 until renderCache.rows
                ) {
                    renderCache.lineIds[anchorRow]
                } else {
                    0L
                }
            synchronized(resizePublicationLock) {
                if (resizeAnchorBinding !== binding || pendingGeometryRequests == 0 && !isResizePublicationPending()) {
                    resizeAnchorBinding = binding
                    resizeAnchorOffset = oldOffset
                    resizeAnchorLineId = anchorLineId
                    resizeAnchorRevision = viewportInteractionRevision
                }
            }
            val target =
                ViewportResizeTarget(
                    binding = binding,
                    settingsRevision = settingsRevision,
                    columns = columns,
                    rows = rows,
                    pixelWidth = pixelWidth,
                    pixelHeight = pixelHeight,
                )
            return GeometryPreparation.Prepared(
                boundSession = boundSession,
                binding = binding,
                settingsRevision = settingsRevision,
                target = target,
                columns = columns,
                rows = rows,
                pixelWidth = pixelWidth,
                pixelHeight = pixelHeight,
                oldOffset = oldOffset,
                anchorLineId = anchorLineId,
            )
        }

        private sealed interface GeometryStartOutcome {
            data class Accepted(val token: ViewportResizeToken) : GeometryStartOutcome

            data class CompletedWithoutRequest(val failure: Throwable?) : GeometryStartOutcome

            data class Rejected(val failure: Exception) : GeometryStartOutcome
        }

        private sealed interface RawSubmitOutcome {
            data object Accepted : RawSubmitOutcome

            data class Rejected(val failure: Exception) : RawSubmitOutcome
        }

        private inner class GeometryAttempt(
            val token: ViewportResizeToken,
            val prepared: GeometryPreparation.Prepared,
            val force: Boolean,
            val publishWhenUnchanged: Boolean,
            val initialBinding: Boolean,
            val continuation: Boolean,
        ) {
            val boundSession: TerminalSession get() = prepared.boundSession
            val binding: AtomicBoolean get() = prepared.binding
            val settingsRevision: Long get() = prepared.settingsRevision
            val target: ViewportResizeTarget get() = prepared.target
            val columns: Int get() = prepared.columns
            val rows: Int get() = prepared.rows
            val pixelWidth: Int get() = prepared.pixelWidth
            val pixelHeight: Int get() = prepared.pixelHeight

            @Volatile var anchoring: Boolean = false
            @Volatile var submitReturned: Boolean = false
            @Volatile var accepted: Boolean = false
            @Volatile var completionReceived: Boolean = false
            @Volatile var completionProcessed: Boolean = false
            @Volatile var completionFailure: Throwable? = null
            @Volatile var continuationAttempted: Boolean = false
            @Volatile var continuationTransferred: Boolean = false
            @Volatile var continuationFailure: Throwable? = null
            @Volatile var continuationFailureKnown: Boolean = false
            @Volatile var installExecuted: Boolean = false
            @Volatile var installSucceeded: Boolean = false

            fun buildApply(): () -> (() -> Unit)? {
                val oldOffset = prepared.oldOffset
                val anchorLineId = prepared.anchorLineId
                return {
                    var requestedOffset = oldOffset
                    var requestedAnchorLineId = anchorLineId
                    var requestedRevision = 0L
                    synchronized(resizePublicationLock) {
                        if (resizeAnchorBinding === binding) {
                            requestedOffset = resizeAnchorOffset
                            requestedAnchorLineId = resizeAnchorLineId
                            requestedRevision = resizeAnchorRevision
                        }
                    }
                    val pixelsUpdated = !initialBinding && boundSession.tryUpdateViewportPixels(columns, rows, pixelWidth, pixelHeight)
                    synchronized(resizePublicationLock) {
                        anchoring = !pixelsUpdated || resizeResultPending
                        if (anchoring) resizeResultPending = true
                    }
                    val resizedGrid = !pixelsUpdated
                    val resizedViewport =
                        if (!anchoring) {
                            null
                        } else {
                            val currentOffset = resolveResizeOffset(boundSession, requestedOffset, requestedAnchorLineId)
                            if (pixelsUpdated) {
                                var anchor: TerminalViewportResizeResult? = null
                                boundSession.readRenderFrame(currentOffset) { frame ->
                                    anchor =
                                        TerminalViewportResizeResult(frame.scrollbackOffset, frame.historySize, frame.discardedCount)
                                }
                                anchor
                            } else {
                                boundSession.tryResizeViewport(columns, rows, currentOffset, pixelWidth, pixelHeight)
                            }
                        }
                    if (anchoring && resizedViewport == null) {
                        throw CancellationException("Terminal session closed before resize")
                    }
                    val install: () -> Unit = install@{
                        installExecuted = true
                        if (resizedViewport != null) {
                            if (resizedGrid) selectionController.clearSelection(notify = false)
                            if (requestedRevision == viewportInteractionRevision) {
                                viewportController.anchorAfterResize(
                                    resizedViewport.scrollbackOffset,
                                    resizedViewport.historySize,
                                    resizedViewport.discardedCount,
                                    anchorLineId = requestedAnchorLineId,
                                )
                            }
                            if (resizedGrid) selectionController.publishChange()
                        }
                        if (publishWhenUnchanged) publishViewportState(renderCache.historySize)
                        if (resizedViewport != null && requestedRevision != viewportInteractionRevision) {
                            if (!binding.get() || session !== boundSession || width <= 0 || height <= 0) {
                                throw CancellationException("Terminal binding changed before resize anchoring")
                            }
                            // Internal anchor retry continues only this token and never goes through the immediate route.
                            attemptAnchorContinuationOnEdt(this)
                            return@install
                        }
                        lastResizedColumns = columns
                        lastResizedRows = rows
                        lastResizedPixelWidth = pixelWidth
                        lastResizedPixelHeight = pixelHeight
                        requestRenderFromSession(boundSession)
                        installSucceeded = true
                    }
                    install
                }
            }
        }

        private fun beginGeometryStack() {
            geometryStackDepth++
        }

        private fun endGeometryStack() {
            geometryStackDepth--
            if (geometryStackDepth == 0 && !geometryEvaluationDriving && geometryEvaluationRequested) {
                driveGeometryEvaluationOnEdt()
            }
        }

        private fun requestGeometryReevaluationOnEdt() {
            geometryEvaluationRequested = true
            if (geometryStackDepth == 0 && !geometryEvaluationDriving) {
                driveGeometryEvaluationOnEdt()
            }
        }

        private fun driveGeometryEvaluationOnEdt() {
            if (geometryEvaluationDriving) return
            geometryEvaluationDriving = true
            try {
                var iterations = 0
                while (geometryEvaluationRequested && geometryStackDepth == 0 && !disposed && iterations++ < 64) {
                    geometryEvaluationRequested = false
                    evaluateGeometryOnEdt()
                }
            } finally {
                geometryEvaluationDriving = false
            }
        }

        private fun submitAttemptRaw(
            attempt: GeometryAttempt,
            registerToken: Boolean,
        ): RawSubmitOutcome {
            var outcome: RawSubmitOutcome = RawSubmitOutcome.Accepted
            beginGeometryStack()
            try {
                pendingGeometryRequests++
                try {
                    sessionMutations.submit(
                        attempt.boundSession,
                        attempt.binding::get,
                        geometry = !attempt.initialBinding,
                        apply = attempt.buildApply(),
                        complete = { failure -> onAttemptComplete(attempt, failure) },
                    )
                    if (registerToken) resizeCoalescer.registerAccepted(attempt.token)
                    attempt.accepted = true
                    attempt.submitReturned = true
                    if (attempt.completionReceived && !attempt.completionProcessed && !attempt.token.settled) {
                        processAttemptCompletionOnEdt(attempt)
                    }
                } catch (failure: Exception) {
                    attempt.submitReturned = true
                    attempt.accepted = false
                    pendingGeometryRequests--
                    outcome = RawSubmitOutcome.Rejected(failure)
                }
            } finally {
                endGeometryStack()
            }
            return outcome
        }

        private fun onAttemptComplete(
            attempt: GeometryAttempt,
            failure: Throwable?,
        ) {
            attempt.completionReceived = true
            attempt.completionFailure = failure
            pendingGeometryRequests--
            // Completion before submit returned is recorded and settled only after acceptance is explicit.
            if (!attempt.submitReturned) return
            processAttemptCompletionOnEdt(attempt)
        }

        private fun processAttemptCompletionOnEdt(attempt: GeometryAttempt) {
            if (attempt.completionProcessed) return
            attempt.completionProcessed = true
            if (!attempt.accepted) return
            val token = attempt.token
            if (token.settled) return
            if (token.attemptChainOwner !== attempt) return
            var effectiveFailure = attempt.completionFailure
            if (attempt.continuationAttempted && !attempt.continuationTransferred && attempt.continuationFailureKnown) {
                effectiveFailure = attempt.continuationFailure
            }
            try {
                val abandonedAnchor =
                    pendingGeometryRequests == 0 &&
                        effectiveFailure != null &&
                        synchronized(resizePublicationLock) { resizeResultPending }
                if (abandonedAnchor || attempt.anchoring) {
                    synchronized(resizePublicationLock) { resizeResultPending = false }
                    // A rebind may have deferred its own first frame while this result was pending.
                    if (!disposed) {
                        session?.let { currentSession ->
                            resizePublicationSession = currentSession
                            resizePublicationGeneration = currentSession.renderGeneration.value
                            requestRenderFromSession(currentSession)
                        }
                    }
                }
                if (attempt.force && effectiveFailure == null) {
                    // Admission protects the resize itself, not readiness of a
                    // host awaiting the latest viewport. Later geometry may be
                    // queued, or changed bounds may not have emitted their event yet.
                    val currentGrid = visibleGridSize()
                    if (pendingGeometryRequests != 0 ||
                        width <= 0 ||
                        height <= 0 ||
                        currentGrid.width != attempt.columns ||
                        currentGrid.height != attempt.rows ||
                        gridPixelExtent(attempt.columns, metrics.cellWidth, 0) != attempt.pixelWidth ||
                        gridPixelExtent(attempt.rows, metrics.cellHeight, 0) != attempt.pixelHeight
                    ) {
                        effectiveFailure = CancellationException("Viewport geometry changed before completion")
                    }
                }
            } catch (next: Exception) {
                effectiveFailure = preserveSwingFailure(effectiveFailure, next)
            }
            val installFinalSuccess =
                attempt.installSucceeded &&
                    attempt.completionFailure == null &&
                    !attempt.continuationTransferred
            settleLogicalTokenOnEdt(token, attempt, effectiveFailure, installFinalSuccess)
        }

        private fun settleLogicalTokenOnEdt(
            token: ViewportResizeToken,
            attempt: GeometryAttempt?,
            failure: Throwable?,
            installFinalSuccess: Boolean,
        ) {
            if (token.settled) return
            token.settled = true
            token.attemptChainOwner = null
            resizeCoalescer.settleToken(token)
            if (installFinalSuccess && attempt != null) {
                token.installSucceeded = true
                geometryNeedsRecoveryRetry = false
                resizeCoalescer.advanceLastInstalled(
                    token = token,
                    installedTarget = attempt.target,
                    currentBindingIdentity = bindingIdentity,
                    bindingActive = bindingIdentity.get() && session === attempt.boundSession,
                    currentSettingsRevision = settingsReloadRevision,
                )
            } else if (failure != null) {
                geometryNeedsRecoveryRetry = true
            }
            try {
                token.onComplete(failure)
            } finally {
                requestGeometryReevaluationOnEdt()
            }
        }

        private fun startLogicalGeometryRequestOnEdt(
            kind: ViewportResizeRequestKind,
            force: Boolean,
            publishWhenUnchanged: Boolean,
            initialBinding: Boolean,
            onComplete: (Throwable?) -> Unit,
        ): GeometryStartOutcome {
            val preparation = prepareGeometryRequestOnEdt(publishWhenUnchanged, force, initialBinding)
            return when (preparation) {
                is GeometryPreparation.NotRequested -> GeometryStartOutcome.CompletedWithoutRequest(preparation.failure)
                is GeometryPreparation.Prepared -> {
                    val token =
                        resizeCoalescer.createToken(
                            kind = kind,
                            binding = preparation.binding,
                            settingsRevision = preparation.settingsRevision,
                            target = preparation.target,
                            onComplete = onComplete,
                        )
                    val attempt =
                        GeometryAttempt(
                            token = token,
                            prepared = preparation,
                            force = force,
                            publishWhenUnchanged = publishWhenUnchanged,
                            initialBinding = initialBinding,
                            continuation = false,
                        )
                    token.attemptChainOwner = attempt
                    token.latestTarget = preparation.target
                    when (val raw = submitAttemptRaw(attempt, registerToken = true)) {
                        RawSubmitOutcome.Accepted -> GeometryStartOutcome.Accepted(token)
                        is RawSubmitOutcome.Rejected -> {
                            token.settled = true
                            token.attemptChainOwner = null
                            GeometryStartOutcome.Rejected(raw.failure)
                        }
                    }
                }
            }
        }

        private fun attemptAnchorContinuationOnEdt(parent: GeometryAttempt) {
            parent.continuationAttempted = true
            val preparation = prepareGeometryRequestOnEdt(publishWhenUnchanged = true, force = true, initialBinding = false)
            when (preparation) {
                is GeometryPreparation.NotRequested -> {
                    parent.continuationFailure = preparation.failure
                    parent.continuationFailureKnown = true
                }
                is GeometryPreparation.Prepared -> {
                    val token = parent.token
                    val child =
                        GeometryAttempt(
                            token = token,
                            prepared = preparation,
                            force = true,
                            publishWhenUnchanged = true,
                            initialBinding = false,
                            continuation = true,
                        )
                    // The child owns final completion before submission so synchronous callbacks cannot be lost.
                    token.attemptChainOwner = child
                    token.latestTarget = preparation.target
                    when (val raw = submitAttemptRaw(child, registerToken = false)) {
                        RawSubmitOutcome.Accepted -> {
                            parent.continuationTransferred = true
                        }
                        is RawSubmitOutcome.Rejected -> {
                            token.attemptChainOwner = parent
                            parent.continuationFailure = raw.failure
                            parent.continuationFailureKnown = true
                        }
                    }
                }
            }
        }

        private fun requestGeometryNowOnEdt(
            force: Boolean,
            publishWhenUnchanged: Boolean,
            propagateRejection: Boolean,
            onComplete: (Throwable?) -> Unit,
        ): Boolean {
            beginGeometryStack()
            var accepted = false
            var syncOutcome = false
            try {
                val target = computeVisibleResizeTargetOnEdt()
                if (target != null) {
                    resizeCoalescer.beginExplicit(target)
                    geometryNeedsRecoveryRetry = false
                    rejectionWaitingForOutstanding = false
                    automaticRetryDeadlineReady = false
                    automaticRetryDeadlineTarget = null
                } else {
                    resizeCoalescer.clearForExplicitUnavailable()
                    geometryNeedsRecoveryRetry = false
                    rejectionWaitingForOutstanding = false
                    automaticRetryDeadlineReady = false
                    automaticRetryDeadlineTarget = null
                }
                when (
                    val outcome =
                        startLogicalGeometryRequestOnEdt(
                            kind = ViewportResizeRequestKind.EXPLICIT,
                            force = force,
                            publishWhenUnchanged = publishWhenUnchanged,
                            initialBinding = false,
                            onComplete = onComplete,
                        )
                ) {
                    is GeometryStartOutcome.Accepted -> accepted = true
                    is GeometryStartOutcome.CompletedWithoutRequest -> {
                        syncOutcome = true
                        if (outcome.failure != null && target != null) geometryNeedsRecoveryRetry = true
                        onComplete(outcome.failure)
                    }
                    is GeometryStartOutcome.Rejected -> {
                        syncOutcome = true
                        if (target != null) {
                            geometryNeedsRecoveryRetry = true
                            rejectionWaitingForOutstanding = resizeCoalescer.hasOutstandingForCurrentBinding()
                        }
                        if (propagateRejection) throw outcome.failure
                        onComplete(outcome.failure)
                    }
                }
            } finally {
                if (syncOutcome) geometryEvaluationRequested = true
                endGeometryStack()
            }
            return accepted
        }

        private fun onViewportResizeDeadlineOnEdt(
            kind: ViewportResizeDeadlineKind,
            target: ViewportResizeTarget?,
        ) {
            if (disposed) return
            when (kind) {
                ViewportResizeDeadlineKind.AUTOMATIC -> {
                    requestGeometryReevaluationOnEdt()
                }
                ViewportResizeDeadlineKind.RETRY -> {
                    if (initialBindState == InitialBindState.PENDING ||
                        initialBindState == InitialBindState.AWAITING_POSITIVE_SIZE
                    ) {
                        if (initialBindState == InitialBindState.AWAITING_POSITIVE_SIZE) {
                            initialBindState = InitialBindState.PENDING
                        }
                        val observed = computeVisibleResizeTargetOnEdt() ?: return
                        initialBindTarget = observed
                        resizeCoalescer.observeInitial(observed)
                        submitInitialLatestOnEdt()
                    } else {
                        if (target != null) {
                            automaticRetryDeadlineReady = true
                            automaticRetryDeadlineTarget = target
                        }
                        requestGeometryReevaluationOnEdt()
                    }
                }
            }
        }

        private fun evaluateGeometryOnEdt() {
            if (disposed) return
            if (!resizeCoalescer.isActive) return
            val binding = bindingIdentity
            if (!binding.get() || resizeCoalescer.currentBinding !== binding) return
            val bound = session ?: return
            if (bound.state.value is TerminalSessionState.Closed) {
                resizeCoalescer.cancelPending()
                resizeCoalescer.cancelRetry()
                resizeCoalescer.clearUnavailable()
                geometryNeedsRecoveryRetry = false
                rejectionWaitingForOutstanding = false
                automaticRetryDeadlineReady = false
                automaticRetryDeadlineTarget = null
                return
            }
            if (initialBindState == InitialBindState.AWAITING_POSITIVE_SIZE ||
                initialBindState == InitialBindState.PENDING
            ) {
                return
            }
            val observed = computeVisibleResizeTargetOnEdt()
            if (observed == null) {
                resizeCoalescer.observeAutomatic(null)
                geometryNeedsRecoveryRetry = false
                rejectionWaitingForOutstanding = false
                automaticRetryDeadlineReady = false
                automaticRetryDeadlineTarget = null
                return
            }
            val desiredBefore = resizeCoalescer.desiredTarget()
            if (desiredBefore != observed) {
                resizeCoalescer.setDesired(observed)
            }
            val actual = readActualSessionGridOnEdt(bound)
            val now = viewportResizeClock.nowMillis()
            val pendingInfo = resizeCoalescer.pendingObservation
            if (pendingInfo != null && pendingInfo.target != observed) {
                resizeCoalescer.pendingUpdateTarget(observed, now)
                return
            }
            val effectivePending = resizeCoalescer.pendingObservation
            val pendingDue =
                effectivePending != null &&
                    (
                        effectivePending.dueDispatched ||
                            now >= effectivePending.dueAt(resizeCoalescer.quietMillis, resizeCoalescer.maxMillis)
                    )
            val latestOutstanding = resizeCoalescer.lastOutstandingForCurrentBinding()
            val coveredByOutstanding = latestOutstanding != null && latestOutstanding.latestTarget == observed
            val coveredByInstalled =
                latestOutstanding == null &&
                    resizeCoalescer.lastInstalledTarget() == observed &&
                    actual != null &&
                    (!actual.metadataAvailable || (actual.columns == observed.columns && actual.rows == observed.rows))
            if (coveredByOutstanding || coveredByInstalled) {
                if (effectivePending != null && effectivePending.target == observed) {
                    resizeCoalescer.cancelPending()
                }
                resizeCoalescer.cancelRetry()
                geometryNeedsRecoveryRetry = false
                rejectionWaitingForOutstanding = false
                automaticRetryDeadlineReady = false
                automaticRetryDeadlineTarget = null
                return
            }
            if (resizeCoalescer.hasAutomaticOutstandingForCurrentBinding()) {
                if (effectivePending == null) resizeCoalescer.observeAutomatic(observed)
                return
            }
            if (rejectionWaitingForOutstanding) {
                if (resizeCoalescer.hasOutstandingForCurrentBinding()) {
                    if (effectivePending == null) resizeCoalescer.observeAutomatic(observed)
                    return
                }
                rejectionWaitingForOutstanding = false
                if (effectivePending != null && !pendingDue) return
            }
            if (effectivePending != null) {
                if (!pendingDue) return
                resizeCoalescer.consumePending()
                attemptAutomaticGeometryOnEdt(observed, bound)
                return
            }
            if (automaticRetryDeadlineReady) {
                automaticRetryDeadlineReady = false
                val retryTarget = automaticRetryDeadlineTarget
                automaticRetryDeadlineTarget = null
                if (retryTarget == observed) {
                    attemptAutomaticGeometryOnEdt(observed, bound)
                    return
                }
            }
            if (geometryNeedsRecoveryRetry) {
                geometryNeedsRecoveryRetry = false
                if (resizeCoalescer.allowAutomaticRetry(observed)) {
                    resizeCoalescer.scheduleRetry(observed, resizeCoalescer.retryMillis)
                }
            }
        }

        private fun attemptAutomaticGeometryOnEdt(
            observed: ViewportResizeTarget,
            bound: TerminalSession,
        ) {
            if (disposed) return
            beginGeometryStack()
            try {
                geometryNeedsRecoveryRetry = false
                baselineRetryObservation(observed)
                when (
                    val outcome =
                        startLogicalGeometryRequestOnEdt(
                            kind = ViewportResizeRequestKind.AUTOMATIC,
                            force = false,
                            publishWhenUnchanged = true,
                            initialBinding = false,
                            onComplete = mutationFailureHandler,
                        )
                ) {
                    is GeometryStartOutcome.Accepted -> {
                        rejectionWaitingForOutstanding = false
                    }
                    is GeometryStartOutcome.CompletedWithoutRequest -> {
                        val failure = outcome.failure
                        if (failure != null) {
                            mutationFailureHandler(failure)
                            geometryNeedsRecoveryRetry = true
                        }
                        requestGeometryReevaluationOnEdt()
                    }
                    is GeometryStartOutcome.Rejected -> {
                        val failure = outcome.failure
                        mutationFailureHandler(failure)
                        if (resizeCoalescer.hasOutstandingForCurrentBinding()) {
                            rejectionWaitingForOutstanding = true
                            geometryNeedsRecoveryRetry = false
                        } else {
                            rejectionWaitingForOutstanding = false
                            geometryNeedsRecoveryRetry = true
                        }
                        requestGeometryReevaluationOnEdt()
                    }
                }
            } finally {
                endGeometryStack()
            }
        }

        private fun baselineRetryObservation(observed: ViewportResizeTarget) {
            // Retry allowance resets only when a new target (including explicit retry/rebind) starts.
            if (resizeCoalescer.desiredTarget() != observed) {
                resizeCoalescer.setDesired(observed)
            }
        }

        private fun advanceInitialBindingOnEdt() {
            if (disposed) {
                deliverInitialBindCallbackOnEdt(CancellationException("Terminal view disposed"))
                return
            }
            val bound = session
            if (bound == null) {
                initialBindState = InitialBindState.NONE
                deliverInitialBindCallbackOnEdt(CancellationException("No visible terminal grid is bound"))
                return
            }
            val target = computeVisibleResizeTargetOnEdt()
            if (target == null) {
                initialBindState = InitialBindState.AWAITING_POSITIVE_SIZE
                initialBindTarget = null
                if (width <= 0 || height <= 0) {
                    publishViewportState(renderCache.historySize)
                }
                deliverInitialBindCallbackOnEdt(null)
                return
            }
            initialBindState = InitialBindState.PENDING
            initialBindTarget = target
            resizeCoalescer.observeInitial(target)
            submitInitialLatestOnEdt()
        }

        private fun deliverInitialBindCallbackOnEdt(failure: Throwable?) {
            if (initialBindCallbackDelivered) return
            initialBindCallbackDelivered = true
            val callback = initialBindCallback
            initialBindCallback = null
            callback?.invoke(failure)
        }

        private fun submitInitialLatestOnEdt() {
            if (disposed) return
            if (initialBindState != InitialBindState.PENDING) return
            val binding = bindingIdentity
            if (!binding.get() || initialBindBinding !== binding) return
            val bound = session ?: return
            if (bound.state.value is TerminalSessionState.Closed) {
                initialBindState = InitialBindState.ACKNOWLEDGED
                initialBindTarget = null
                initialBindToken = null
                resizeCoalescer.cancelPending()
                resizeCoalescer.cancelRetry()
                deliverInitialBindCallbackOnEdt(CancellationException("Terminal session closed before resize"))
                return
            }
            if (initialBindToken != null || resizeCoalescer.hasInitialOutstandingForCurrentBinding()) return
            val target = computeVisibleResizeTargetOnEdt()
            if (target == null) {
                initialBindState = InitialBindState.AWAITING_POSITIVE_SIZE
                initialBindTarget = null
                return
            }
            initialBindTarget = target
            resizeCoalescer.observeInitial(target)
            val actual = readActualSessionGridOnEdt(bound)
            if (actual != null &&
                actual.metadataAvailable &&
                actual.columns == target.columns &&
                actual.rows == target.rows
            ) {
                acknowledgeInitialBindingOnEdt(target)
                return
            }
            val propagateRejection = !initialBindCallbackDelivered
            val tokenBinding = binding
            val bindCallbackToDeliver = if (!initialBindCallbackDelivered) initialBindCallback else null
            val holder = arrayOfNulls<ViewportResizeToken>(1)
            val callback: (Throwable?) -> Unit = { failure ->
                onInitialTokenSettledOnEdt(holder[0], failure, tokenBinding, bindCallbackToDeliver)
            }
            beginGeometryStack()
            try {
                val preparation = prepareGeometryRequestOnEdt(publishWhenUnchanged = true, force = false, initialBinding = true)
                when (preparation) {
                    is GeometryPreparation.NotRequested -> {
                        val failure = preparation.failure
                        if (!initialBindCallbackDelivered) deliverInitialBindCallbackOnEdt(failure)
                        handleInitialAfterChainOnEdt(target, failure, installedConfirmed = false)
                    }
                    is GeometryPreparation.Prepared -> {
                        val token =
                            resizeCoalescer.createToken(
                                kind = ViewportResizeRequestKind.INITIAL,
                                binding = preparation.binding,
                                settingsRevision = preparation.settingsRevision,
                                target = preparation.target,
                                onComplete = callback,
                            )
                        holder[0] = token
                        initialBindToken = token
                        val attempt =
                            GeometryAttempt(
                                token = token,
                                prepared = preparation,
                                force = false,
                                publishWhenUnchanged = true,
                                initialBinding = true,
                                continuation = false,
                            )
                        token.attemptChainOwner = attempt
                        token.latestTarget = preparation.target
                        when (val raw = submitAttemptRaw(attempt, registerToken = true)) {
                            RawSubmitOutcome.Accepted -> Unit
                            is RawSubmitOutcome.Rejected -> {
                                token.settled = true
                                token.attemptChainOwner = null
                                if (initialBindToken === token) initialBindToken = null
                                if (propagateRejection) throw raw.failure
                                mutationFailureHandler(raw.failure)
                                handleInitialAfterChainOnEdt(preparation.target, raw.failure, installedConfirmed = false)
                            }
                        }
                    }
                }
            } finally {
                endGeometryStack()
            }
        }

        private fun onInitialTokenSettledOnEdt(
            token: ViewportResizeToken?,
            failure: Throwable?,
            tokenBinding: Any,
            bindCallback: ((Throwable?) -> Unit)?,
        ) {
            if (token != null && initialBindToken === token) initialBindToken = null
            val currentBinding = bindingIdentity
            val tokenIsCurrent =
                currentBinding.get() &&
                    tokenBinding === currentBinding &&
                    initialBindBinding === currentBinding
            if (tokenIsCurrent) {
                if (!initialBindCallbackDelivered) {
                    deliverInitialBindCallbackOnEdt(failure)
                } else if (failure != null && failure !is CancellationException) {
                    mutationFailureHandler(failure)
                }
            } else if (bindCallback != null) {
                // The bind completion of a replaced/unbound binding still receives its own
                // cancellation without touching the replacement binding's callback.
                try {
                    bindCallback(failure)
                } catch (failureFromCallback: Throwable) {
                    throw failureFromCallback
                }
            }
            if (!tokenIsCurrent) return
            handleInitialAfterChainOnEdt(
                token?.latestTarget,
                failure,
                installedConfirmed = token?.installSucceeded == true && failure == null,
            )
        }

        private fun handleInitialAfterChainOnEdt(
            requestedTarget: ViewportResizeTarget?,
            failure: Throwable?,
            installedConfirmed: Boolean,
        ) {
            if (disposed) return
            val binding = bindingIdentity
            if (!binding.get() || initialBindBinding !== binding) return
            if (initialBindState != InitialBindState.PENDING) return
            val bound = session ?: return
            if (bound.state.value is TerminalSessionState.Closed) {
                initialBindState = InitialBindState.ACKNOWLEDGED
                initialBindTarget = null
                resizeCoalescer.cancelPending()
                resizeCoalescer.cancelRetry()
                if (!initialBindCallbackDelivered) {
                    deliverInitialBindCallbackOnEdt(failure ?: CancellationException("Terminal session closed before resize"))
                }
                return
            }
            val targetNow = computeVisibleResizeTargetOnEdt()
            if (targetNow == null) {
                initialBindState = InitialBindState.AWAITING_POSITIVE_SIZE
                initialBindTarget = null
                resizeCoalescer.cancelRetry()
                return
            }
            initialBindTarget = targetNow
            resizeCoalescer.observeInitial(targetNow)
            val actual = readActualSessionGridOnEdt(bound)
            if (actual != null &&
                actual.metadataAvailable &&
                actual.columns == targetNow.columns &&
                actual.rows == targetNow.rows
            ) {
                acknowledgeInitialBindingOnEdt(targetNow)
                return
            }
            if (requestedTarget != targetNow) {
                resizeCoalescer.cancelRetry()
                submitInitialLatestOnEdt()
                return
            }
            if (installedConfirmed && (actual == null || !actual.metadataAvailable)) {
                acknowledgeInitialBindingOnEdt(targetNow)
                return
            }
            if (resizeCoalescer.allowAutomaticRetry(targetNow)) {
                resizeCoalescer.scheduleRetry(targetNow, resizeCoalescer.retryMillis)
            } else {
                resizeCoalescer.cancelRetry()
            }
        }

        private fun acknowledgeInitialBindingOnEdt(target: ViewportResizeTarget) {
            if (disposed) return
            val binding = bindingIdentity
            if (!binding.get() || initialBindBinding !== binding || session == null) return
            val current = computeVisibleResizeTargetOnEdt()
            if (current == null || current != target) return
            initialBindState = InitialBindState.ACKNOWLEDGED
            initialBindTarget = target
            initialBindToken = null
            resizeCoalescer.acknowledgeInstalled(target)
            resizeCoalescer.cancelPending()
            resizeCoalescer.cancelRetry()
            resizeCoalescer.resetRetryAllowance()
            lastResizedColumns = target.columns
            lastResizedRows = target.rows
            lastResizedPixelWidth = target.pixelWidth
            lastResizedPixelHeight = target.pixelHeight
            endAltResizeEmptyHoldOnEdt()
            geometryNeedsRecoveryRetry = false
            rejectionWaitingForOutstanding = false
            if (!initialBindCallbackDelivered) {
                deliverInitialBindCallbackOnEdt(null)
            }
        }


        // Earlier admitted resizes can reflow history after this request captured its viewport.
        private fun resolveResizeOffset(
            session: TerminalSession,
            capturedOffset: Int,
            anchorLineId: Long,
        ): Int {
            if (anchorLineId == 0L) return capturedOffset
            var offset = capturedOffset
            session.readRenderFrameForAbsoluteRange(0, Long.MAX_VALUE) { frame ->
                var row = 0
                while (row < frame.rows) {
                    if (frame.lineId(row) == anchorLineId) {
                        offset = (frame.scrollbackOffset - row).coerceAtLeast(0)
                        break
                    }
                    row++
                }
            }
            return offset
        }

        private fun visibleGridRows(): Int = viewportController.visibleGridRows(settings, metrics, height, renderCache.activeBuffer)

        private fun visibleRenderRows(): Int = viewportController.visibleRenderRows(settings, metrics, height, renderCache.activeBuffer)

        private fun requestedRenderRows(): Int = viewportController.requestedRows(visibleRenderRows())

        private fun visualContentHeightPixels(): Int =
            when {
                !renderCache.hasFrame -> 0
                visualGeometry.rowCount == renderCache.rows -> visualGeometry.visualHeight
                else -> renderCache.rows * metrics.cellHeight
            }

        private fun commandNavigationAnchorRow(): Int =
            if (visualGeometry.rowCount == renderCache.rows) {
                visualGeometry.firstFullyVisibleRow()
            } else {
                0
            }

        private fun resetRenderCaches() {
            copyJob?.cancel()
            copyJob = null
            pasteJob?.cancel()
            pasteJob = null
            hyperlinkJob?.cancel()
            hyperlinkJob = null
            promptAnalysis.reset()
            promptProjection = null
            stickyCommandHeader.reset()
            painter.clearImages()
            renderCache.reset()
            liveCandidateRenderCache.reset()
            updateRegisteredGlyphs(renderCache.registeredGlyphs)
            terminalAccessibility?.invalidate()
        }

        private sealed interface CandidateFrameDecision {
            data object Rejected : CandidateFrameDecision

            data class Accepted(val acknowledgeInitialTarget: ViewportResizeTarget?) : CandidateFrameDecision
        }

        private fun evaluateCandidateFrameOnEdt(
            candidate: TerminalRenderCache,
            closed: Boolean,
            live: Boolean = false,
            allowExpiredAltResizeEmptyToken: Long = 0L,
        ): CandidateFrameDecision {
            if (!closed) {
                if (shouldRejectStaleCandidateFrameOnEdt(candidate)) return CandidateFrameDecision.Rejected
                val initialDecision = initialCandidateDecisionOnEdt(candidate)
                if (initialDecision == 1) return CandidateFrameDecision.Rejected
                if (shouldRejectAltResizeEmptyCandidateOnEdt(candidate, allowExpiredAltResizeEmptyToken)) {
                    beginOrContinueAltResizeEmptyHoldOnEdt(candidate, live)
                    altResizeStaleHold = true
                    return CandidateFrameDecision.Rejected
                }
                val keepEmptyHold = shouldKeepAltResizeEmptyHoldAfterContentAcceptOnEdt(candidate)
                val sequence = candidate.resizeSequence
                if (sequence > 0L) {
                    lastInstalledFrameResizeSequence = maxOf(lastInstalledFrameResizeSequence, sequence)
                }
                installedFrameBinding = bindingIdentity
                if (!keepEmptyHold) endAltResizeEmptyHoldOnEdt()
                val acknowledgeTarget = if (initialDecision == 2) initialBindTarget else null
                return CandidateFrameDecision.Accepted(acknowledgeTarget)
            }
            endAltResizeEmptyHoldOnEdt()
            installedFrameBinding = bindingIdentity
            return CandidateFrameDecision.Accepted(null)
        }

        private fun shouldRejectStaleCandidateFrameOnEdt(candidate: TerminalRenderCache): Boolean {
            val sequence = candidate.resizeSequence
            val holdSequence =
                if (altResizeEmptyHoldToken != 0L && altResizeEmptyHoldSequence > 0L) {
                    altResizeEmptyHoldSequence
                } else {
                    0L
                }
            if (sequence <= 0L) {
                // Legacy frames keep their existing allowance outside an active resize
                // hold; during a hold with known sequence they must not end the hold.
                return holdSequence > 0L
            }
            if (lastInstalledFrameResizeSequence > 0L && sequence < lastInstalledFrameResizeSequence) return true
            if (holdSequence > 0L && sequence < holdSequence) return true
            return false
        }

        private fun initialCandidateDecisionOnEdt(candidate: TerminalRenderCache): Int {
            // Returns 0=allow, 1=suppress (mismatched startup frame), 2=allow and acknowledge initial target.
            if (initialBindState != InitialBindState.PENDING) return 0
            val binding = bindingIdentity
            if (!binding.get() || initialBindBinding !== binding) return 0
            if (session?.state?.value is TerminalSessionState.Closed) return 0
            val target = initialBindTarget ?: return 0
            // Legacy frames without buffer phase provenance cannot expose reliable
            // terminal grid metadata (terminalRows falls back to viewport rows); never suppress them.
            if (candidate.bufferPhase == 0L) return 0
            val candidateColumns = if (candidate.terminalColumns > 0) candidate.terminalColumns else candidate.columns
            val candidateRows = if (candidate.terminalRows > 0) candidate.terminalRows else candidate.rows
            return if (candidateColumns == target.columns && candidateRows == target.rows) 2 else 1
        }

        private fun shouldRejectAltResizeEmptyCandidateOnEdt(
            candidate: TerminalRenderCache,
            allowExpiredToken: Long = 0L,
        ): Boolean {
            if (candidate.activeBuffer != TerminalRenderBufferKind.ALTERNATE) return false
            val current = renderCache
            if (!current.hasFrame || current.activeBuffer != TerminalRenderBufferKind.ALTERNATE) return false
            if (!current.hasRetainableVisibleContent(hyperlinkPresentationContextFor(current))) return false
            if (current.bufferPhase == 0L || candidate.bufferPhase == 0L) return false
            if (current.bufferPhase != candidate.bufferPhase) return false
            val binding = bindingIdentity
            if (installedFrameBinding !== binding || !binding.get()) return false
            val hasTransitionEvidence =
                candidate.resizeCleared ||
                    hasNewerResizeSequenceEvidenceOnEdt(candidate, current) ||
                    hasChangedTerminalGridEvidenceOnEdt(candidate, current)
            if (!hasTransitionEvidence) return false
            if (allowExpiredToken != 0L &&
                altResizeEmptyHoldToken == allowExpiredToken &&
                altResizeEmptyHoldBinding === binding &&
                altResizeEmptyHoldPhase == candidate.bufferPhase
            ) {
                return false
            }
            if (candidate.hasVisibleImageContent()) return false
            val sparseLimit = candidate.altResizeSparseCellLimit()
            val contentCells =
                candidate.visibleContentCellCount(
                    hyperlinkContext = hyperlinkPresentationContextFor(candidate),
                    stopAfter = sparseLimit,
                )
            return contentCells <= sparseLimit
        }

        /**
         * An accepted frame only ends an active resize hold when it moves to the
         * resized grid or a new buffer. Re-reading the same installed old-grid
         * content (for example while synchronized output still defers the new frame)
         * must not cancel the hold or its deadline.
         */
        private fun shouldKeepAltResizeEmptyHoldAfterContentAcceptOnEdt(candidate: TerminalRenderCache): Boolean {
            if (altResizeEmptyHoldToken == 0L) return false
            val binding = bindingIdentity
            if (altResizeEmptyHoldBinding !== binding || !binding.get()) return false
            if (candidate.activeBuffer != TerminalRenderBufferKind.ALTERNATE) return false
            if (candidate.bufferPhase != altResizeEmptyHoldPhase) return false
            if (!candidate.hasRetainableVisibleContent(hyperlinkPresentationContextFor(candidate))) return false
            val current = renderCache
            return !candidate.resizeCleared &&
                !hasNewerResizeSequenceEvidenceOnEdt(candidate, current) &&
                !hasChangedTerminalGridEvidenceOnEdt(candidate, current)
        }

        private fun hasNewerResizeSequenceEvidenceOnEdt(
            candidate: TerminalRenderCache,
            current: TerminalRenderCache,
        ): Boolean {
            val installedSequence = maxOf(lastInstalledFrameResizeSequence, current.resizeSequence)
            return candidate.resizeSequence > installedSequence
        }

        private fun hasChangedTerminalGridEvidenceOnEdt(
            candidate: TerminalRenderCache,
            current: TerminalRenderCache,
        ): Boolean {
            val candidateColumns = candidate.terminalColumns
            val candidateRows = candidate.terminalRows
            val currentColumns = current.terminalColumns
            val currentRows = current.terminalRows
            if (candidateColumns <= 0 || candidateRows <= 0 || currentColumns <= 0 || currentRows <= 0) return false
            return candidateColumns != currentColumns || candidateRows != currentRows
        }

        private fun beginOrContinueAltResizeEmptyHoldOnEdt(
            candidate: TerminalRenderCache,
            live: Boolean,
        ) {
            val binding = bindingIdentity
            val sameHold =
                altResizeEmptyHoldToken != 0L &&
                    altResizeEmptyHoldBinding === binding &&
                    altResizeEmptyHoldPhase == candidate.bufferPhase
            if (sameHold) {
                // Keep the original deadline; repeated empty candidates and later resizes
                // do not extend this hold.
                altResizeEmptyHoldLive = live
                if (candidate.resizeSequence > altResizeEmptyHoldSequence) {
                    altResizeEmptyHoldSequence = candidate.resizeSequence
                }
                return
            }
            endAltResizeEmptyHoldOnEdt()
            val token = ++altResizeEmptyHoldGeneration
            altResizeEmptyHoldToken = token
            altResizeEmptyHoldBinding = binding
            altResizeEmptyHoldPhase = candidate.bufferPhase
            altResizeEmptyHoldSequence = candidate.resizeSequence
            altResizeEmptyHoldLive = live
            altResizeEmptyHoldDeadline = viewportResizeClock.nowMillis() + ALT_RESIZE_EMPTY_HOLD_TIMEOUT_MILLIS
            altResizeEmptyHoldScheduled =
                viewportResizeScheduler.schedule(ALT_RESIZE_EMPTY_HOLD_TIMEOUT_MILLIS) {
                    val callback =
                        Runnable {
                            onAltResizeEmptyHoldTimeoutOnEdt(token, binding)
                        }
                    if (SwingUtilities.isEventDispatchThread()) {
                        callback.run()
                    } else {
                        SwingUtilities.invokeLater(callback)
                    }
                }
        }

        private fun endAltResizeEmptyHoldOnEdt() {
            altResizeEmptyHoldScheduled?.cancel()
            altResizeEmptyHoldScheduled = null
            altResizeEmptyHoldToken = 0L
            altResizeEmptyHoldBinding = null
            altResizeEmptyHoldPhase = 0L
            altResizeEmptyHoldSequence = 0L
            altResizeEmptyHoldLive = false
            altResizeEmptyHoldDeadline = 0L
            altResizeStaleHold = false
        }

        private fun onAltResizeEmptyHoldTimeoutOnEdt(
            token: Long,
            binding: Any,
        ) {
            if (altResizeEmptyHoldToken != token || altResizeEmptyHoldBinding !== binding) return
            if (disposed ||
                bindingIdentity !== binding ||
                !binding.get() ||
                session == null ||
                session?.state?.value is TerminalSessionState.Closed
            ) {
                endAltResizeEmptyHoldOnEdt()
                return
            }
            val bound = session ?: run {
                endAltResizeEmptyHoldOnEdt()
                return
            }
            val live = altResizeEmptyHoldLive
            altResizeEmptyHoldScheduled = null
            try {
                refreshRenderCacheFromSession(bound, live = live, allowExpiredAltResizeEmptyToken = token)
            } finally {
                if (altResizeEmptyHoldToken == token) endAltResizeEmptyHoldOnEdt()
            }
        }

        private fun handlePublishedFrameOnEdt() =
            synchronized(resizePublicationLock) {
                if (!isResizePublicationPending()) {
                    renderFrameController.handlePublishedFrame()
                }
            }

        // A pre-resize publication must not replace the newly installed history baseline.
        private fun isResizePublicationPending(): Boolean {
            if (session?.state?.value is TerminalSessionState.Closed) {
                resizeResultPending = false
                resizePublicationSession = null
                return false
            }
            if (resizeResultPending) return true
            val pending = resizePublicationSession ?: return false
            if (pending === session && !pending.isClosed && pending.renderGeneration.value == resizePublicationGeneration) return true
            resizePublicationSession = null
            return false
        }

        private fun refreshRenderCacheFromSession(
            session: TerminalSession,
            live: Boolean = false,
            allowExpiredAltResizeEmptyToken: Long = 0L,
        ) {
            var acknowledgeInitialTarget: ViewportResizeTarget? = null
            synchronized(resizePublicationLock) {
                if (session !== this.session) return
                if (!bindingIdentity.get()) return
                if (isResizePublicationPending()) return
                val closed = session.state.value is TerminalSessionState.Closed
                scrollbarOverlay.retainedOutput = closed
                if (closed &&
                    settings.promptDecoration == SwingPromptDecoration.DIVIDER &&
                    renderCache.activeBuffer != TerminalRenderBufferKind.ALTERNATE
                ) {
                    retainedViewport = null
                    updatePromptDividers(session)
                    liveCandidateRenderCache.updateFrom(
                        session,
                        viewportController.requestedOffset,
                        requestedRenderRows(),
                        session.registeredGlyphs.value,
                    )
                    if (!liveCandidateRenderCache.hasFrame) return
                    evaluateCandidateFrameOnEdt(liveCandidateRenderCache, closed = true)
                    renderCache.updateFrom(liveCandidateRenderCache)
                } else if (closed) {
                    val hadRetainedViewport = retainedViewport != null
                    val viewport = retainedViewport ?: RetainedFrameViewport(session).also { retainedViewport = it }
                    viewport.visibleRows = visibleGridRows()
                    val previousHistory = renderCache.historySize
                    val finalGlyphs = session.registeredGlyphs.value
                    renderCache.updateFrom(viewport, viewportController.requestedOffset, requestedRenderRows(), finalGlyphs)
                    if (hadRetainedViewport && previousHistory != renderCache.historySize) {
                        val offset =
                            if (viewportController.requestedOffset == 0) {
                                0
                            } else {
                                (viewportController.requestedOffset.toLong() + renderCache.historySize - previousHistory)
                                    .coerceIn(0L, renderCache.historySize.toLong())
                                    .toInt()
                            }
                        viewportController.anchorAfterResize(offset, renderCache.historySize, renderCache.discardedCount)
                        renderCache.updateFrom(viewport, offset, requestedRenderRows(), finalGlyphs)
                    }
                    endAltResizeEmptyHoldOnEdt()
                    installedFrameBinding = bindingIdentity
                } else if (live) {
                    liveCandidateRenderCache.updateFrom(
                        session,
                        viewportController.requestedOffset,
                        requestedRenderRows(),
                        renderCache.registeredGlyphs,
                    )
                    if (!liveCandidateRenderCache.hasFrame) return
                    val decision =
                        evaluateCandidateFrameOnEdt(
                            liveCandidateRenderCache,
                            closed = false,
                            live = true,
                            allowExpiredAltResizeEmptyToken = allowExpiredAltResizeEmptyToken,
                        )
                    if (decision !is CandidateFrameDecision.Accepted) return
                    renderCache.updateFrom(liveCandidateRenderCache)
                    acknowledgeInitialTarget = decision.acknowledgeInitialTarget
                } else {
                    var admitted = false
                    var publishedAckTarget: ViewportResizeTarget? = null
                    session.readPublishedFrame { published ->
                        if (!published.hasFrame) return@readPublishedFrame
                        val decision =
                            evaluateCandidateFrameOnEdt(
                                published,
                                closed = false,
                                live = false,
                                allowExpiredAltResizeEmptyToken = allowExpiredAltResizeEmptyToken,
                            )
                        if (decision !is CandidateFrameDecision.Accepted) return@readPublishedFrame
                        publishedAckTarget = decision.acknowledgeInitialTarget
                        renderCache.updateFrom(published)
                        admitted = true
                    } ?: return
                    if (!admitted) return
                    acknowledgeInitialTarget = publishedAckTarget
                }
                updateRegisteredGlyphs(renderCache.registeredGlyphs)
                painter.prepareFrame(renderCache)
                terminalAccessibility?.frameChanged()
                selectionController.updateFrame(renderCache)
                inlineShellSuggestion?.let { inline ->
                    if (!session.isCommandEditCurrent(inline.expected) || !inline.reconcile(renderCache)) clearInlineShellSuggestion()
                    repaint()
                }
                hyperlinkDiscoveryController.scheduleForFrame()
                selectionController.publishChange()
            }
            acknowledgeInitialTarget?.let { target ->
                val current = computeVisibleResizeTargetOnEdt()
                if (current == target) acknowledgeInitialBindingOnEdt(target)
            }
        }


        private fun reconcileHyperlinksOnEdt() {
            if (disposed) return
            val boundSession = session ?: return
            refreshRenderCacheFromSession(boundSession)
            hyperlinkDiscoveryController.reconcile()
            val position = pointerPosition(this)
            if (position == null) {
                clearPointerHover()
            } else {
                stickyCommandHeader.updatePointer(position.x, position.y)
                if (stickyCommandHeader.hovered) {
                    clearPointerHover(forgetPointer = false)
                    updatePointerCursor()
                    return
                }
                val markerRow = promptMarkerRowAt(position.x, position.y)
                updateHoveredPromptMarker(markerRow)
                if (markerRow == NO_PROMPT_MARKER_ROW) {
                    hyperlinkController.updatePointerPosition(
                        position.x,
                        position.y,
                        enabled = !mouseController.isMouseTrackingIntercepted(),
                    )
                } else {
                    hyperlinkController.clearHyperlinkHover()
                }
            }
        }

        private fun detachAncestorWindow() {
            ancestorWindow?.removeWindowStateListener(windowStateListener)
            ancestorWindow?.removeWindowFocusListener(windowFocusListener)
            ancestorWindow = null
        }

        private fun requestRenderFromSession(session: TerminalSession) {
            synchronized(resizePublicationLock) {
                if (resizeResultPending) return
                // A reflow can clamp the old presentation offset. Wait for its new projection
                // instead of repeatedly requesting an offset the source cannot publish.
                if (renderCache.hasFrame && viewportController.promptDividers != null && promptProjection == null) return
                if (session.state.value is TerminalSessionState.Closed) {
                    refreshRenderCacheFromSession(session)
                    refreshShellIntegrationDecorations(session)
                    searchController.updateViewportHighlights()
                    publishViewportState(renderCache.historySize)
                    repaint()
                    return
                }
                session.requestRender(
                    scrollbackOffset = viewportController.requestedOffset,
                    viewportRows = requestedRenderRows(),
                )
            }
        }

        private fun refreshShellIntegrationDecorations(session: TerminalSession): Boolean {
            synchronized(resizePublicationLock) {
                if (isResizePublicationPending()) return false
                val decorationsChanged = shellIntegrationDecorations.updateFrom(session.shellIntegrationState, renderCache)
                val gutterActivated =
                    !chrome.promptDecorationsAvailable && session.shellIntegrationState.recordCount() > 0 && canActivatePromptGutter()
                if (gutterActivated) {
                    viewportController.finishScroll()
                    chrome.promptDecorationsAvailable = true
                    if (settings.promptDecoration != SwingPromptDecoration.NONE) {
                        requestGeometryNowOnEdt(
                            force = false,
                            publishWhenUnchanged = true,
                            propagateRejection = true,
                            onComplete = mutationFailureHandler,
                        )
                        preferredSize = preferredGridSize(settings.columns, settings.rows)
                        revalidate()
                        clearPointerHover()
                        requestRenderFromSession(session)
                    }
                }
                val projectionChanged = updatePromptDividers(session)
                return gutterActivated or decorationsChanged or projectionChanged or updateVisualViewportGeometry()
            }
        }

        private fun canActivatePromptGutter(): Boolean {
            if (settings.promptDecoration == SwingPromptDecoration.NONE ||
                renderCache.activeBuffer == TerminalRenderBufferKind.ALTERNATE
            ) {
                return true
            }
            val firstAbsoluteRow = renderCache.discardedCount + renderCache.historySize - renderCache.scrollbackOffset
            var row = 0
            while (row < renderCache.rows) {
                // A prompt-start marker can precede its text. Resizing now would discard
                // the untouched row's identity before the prompt becomes durable output.
                if (shellIntegrationDecorations.hasPromptStartAt(row) &&
                    firstAbsoluteRow + row >= renderCache.outputEndAbsoluteRow
                ) {
                    return false
                }
                row++
            }
            return true
        }

        private fun updatePromptDividers(session: TerminalSession): Boolean {
            promptProjection = promptAnalysis.projection(promptAnalysisRequest(session))
            val previousRange = viewportController.promptDividers?.scrollRange
            val previousOrigin = viewportController.promptDividers?.liveOrigin
            val previousOffset = viewportController.preciseOffset
            viewportController.updatePromptDividers(
                layout = promptProjection,
                enabled =
                    settings.promptDecoration == SwingPromptDecoration.DIVIDER &&
                        renderCache.activeBuffer != TerminalRenderBufferKind.ALTERNATE,
                visibleRows = visibleGridRows(),
                sourceHistorySize = renderCache.historySize,
                sourceDiscardedCount = renderCache.discardedCount,
                scrollOnOutput = settings.scrollOnOutput,
                retainedOutput = session.state.value is TerminalSessionState.Closed,
            )
            return previousRange != viewportController.promptDividers?.scrollRange ||
                previousOrigin != viewportController.promptDividers?.liveOrigin ||
                previousOffset != viewportController.preciseOffset
        }

        private fun updateRegisteredGlyphs(glyphs: TerminalRenderGlyphs) {
            painter.updateRegisteredGlyphs(glyphs)
            stickyCommandHeader.updateRegisteredGlyphs(glyphs)
        }

        private fun updateVisualViewportGeometry(): Boolean {
            val chromeChanged = updateChromeLayout()
            val viewportPixelHeight = viewportController.viewportPixelHeight(settings, height, renderCache.activeBuffer)
            val layoutChanged =
                visualGeometry.updateLayout(
                    metrics = metrics,
                    rows = renderCache.rows,
                    viewportPixelHeight = viewportPixelHeight,
                    dividers = viewportController.promptDividers,
                    firstAbsoluteRow = renderCache.discardedCount + renderCache.historySize - renderCache.scrollbackOffset,
                )
            viewportController.updateCellHeight(metrics.cellHeight)
            val originChanged =
                visualGeometry.updateContentOrigin(
                    viewportController.promptDividers?.let { dividers ->
                        val firstRow = renderCache.discardedCount + renderCache.historySize - renderCache.scrollbackOffset
                        val desired =
                            (dividers.rowBoundary(firstRow) - dividers.liveOrigin + viewportController.preciseOffset) * metrics.cellHeight
                        desired.coerceIn(minOf(0.0, viewportPixelHeight.toDouble() - visualGeometry.visualHeight), 0.0)
                    } ?: viewportController.contentOriginY(
                        cacheScrollbackOffset = renderCache.scrollbackOffset,
                        cacheRows = renderCache.rows,
                        cellHeight = metrics.cellHeight,
                        viewportHeightPixels = viewportPixelHeight,
                        visibleGridRows = visibleGridRows(),
                    ),
                )
            val headerChanged =
                session?.let {
                    stickyCommandHeader.update(
                        it.shellIntegrationState,
                        renderCache,
                        visualGeometry,
                        settings,
                        metrics,
                        width,
                        height,
                        graphicsConfiguration,
                        promptRetained,
                    )
                } ?: false
            session?.let {
                if (renderCache.activeBuffer == TerminalRenderBufferKind.PRIMARY &&
                    (
                        settings.promptDecoration == SwingPromptDecoration.DIVIDER ||
                            settings.stickyCommandHeadersEnabled &&
                            stickyCommandHeader.promptLineId != 0L
                    )
                ) {
                    promptAnalysis.request(promptAnalysisRequest(it))
                } else {
                    promptAnalysis.reset()
                }
            }
            refreshHyperlinkHover()
            val changed = chromeChanged or layoutChanged or originChanged or headerChanged
            if (changed) terminalAccessibility?.invalidate()
            return changed
        }

        private fun promptAnalysisRequest(session: TerminalSession): PromptDecorationAnalysis.Request =
            PromptDecorationAnalysis.Request(
                reader = session,
                state = session.shellIntegrationState,
                contentGeneration = renderCache.contentGeneration,
                historyGeneration = renderCache.historyContentGeneration,
                revision = session.shellIntegrationState.revision.value,
                visibleRows = visibleGridRows(),
                retainedOutput = session.state.value is TerminalSessionState.Closed,
                anchorLineId = viewportController.promptAnchorLineId,
                promptLineId = stickyCommandHeader.promptLineId,
            )

        private fun selectionPointerY(
            x: Int,
            y: Int,
        ): Int = if (stickyCommandHeader.contains(x, y)) stickyCommandHeader.bottom else y

        private fun updateChromeLayout(): Boolean =
            chrome.updateLayout(settings, metrics, width, height, renderCache.columns, renderCache.rows)

        private fun gridPixelExtent(
            cells: Int,
            cellSize: Int,
            inset: Int,
        ): Int {
            require(cells > 0) { "grid dimensions must be positive" }
            val extent = cells.toLong() * cellSize + inset
            require(extent in 1..Int.MAX_VALUE.toLong()) { "grid size exceeds the integer pixel range" }
            return extent.toInt()
        }

        private fun buildMetrics(settings: SwingSettings): SwingMetrics {
            val metricsSource: FontMetrics = getFontMetrics(settings.font)
            val result = SwingMetrics.from(metricsSource, settings.lineHeight, settings.columnSpacing)
            for (buffer in TerminalRenderBufferKind.entries) {
                gridPixelExtent(settings.columns, result.cellWidth, chrome.horizontalInset(settings, buffer))
                gridPixelExtent(settings.rows, result.cellHeight, chrome.verticalInset(settings, buffer))
            }
            return result
        }

        private fun runOnEdt(action: Runnable) {
            if (SwingUtilities.isEventDispatchThread()) {
                action.run()
            } else {
                hostServices.uiDispatcher.dispatch(action)
            }
        }

        private companion object {
            private const val NO_HYPERLINK_ID = 0
            private const val NO_PROMPT_MARKER_ROW = -1
            private const val NO_RESIZE_DIMENSION = -1
            private const val MIN_TIMER_DELAY_MILLIS = 1
            private const val ALT_RESIZE_EMPTY_HOLD_TIMEOUT_MILLIS = 600L

            // One row covers a fractional component height and one covers the
            // translated leading/trailing edge during smooth row animation.
            private const val TRANSIENT_RENDER_ROW_RESERVE = 2

            private val HAND_CURSOR: Cursor = Cursor.getPredefinedCursor(Cursor.HAND_CURSOR)
            private val DEFAULT_CURSOR: Cursor = Cursor.getDefaultCursor()
            private val APPLICATION_POINTER_CURSORS: Array<Cursor> =
                Array(TerminalPointerShape.entries.size) { index ->
                    val type =
                        when (TerminalPointerShape.entries[index]) {
                            TerminalPointerShape.DEFAULT -> Cursor.DEFAULT_CURSOR
                            TerminalPointerShape.CROSSHAIR -> Cursor.CROSSHAIR_CURSOR
                            TerminalPointerShape.TEXT -> Cursor.TEXT_CURSOR
                            TerminalPointerShape.WAIT -> Cursor.WAIT_CURSOR
                            TerminalPointerShape.SW_RESIZE -> Cursor.SW_RESIZE_CURSOR
                            TerminalPointerShape.SE_RESIZE -> Cursor.SE_RESIZE_CURSOR
                            TerminalPointerShape.NW_RESIZE -> Cursor.NW_RESIZE_CURSOR
                            TerminalPointerShape.NE_RESIZE -> Cursor.NE_RESIZE_CURSOR
                            TerminalPointerShape.N_RESIZE -> Cursor.N_RESIZE_CURSOR
                            TerminalPointerShape.S_RESIZE -> Cursor.S_RESIZE_CURSOR
                            TerminalPointerShape.W_RESIZE -> Cursor.W_RESIZE_CURSOR
                            TerminalPointerShape.E_RESIZE -> Cursor.E_RESIZE_CURSOR
                            TerminalPointerShape.POINTER -> Cursor.HAND_CURSOR
                            TerminalPointerShape.MOVE -> Cursor.MOVE_CURSOR
                        }
                    Cursor.getPredefinedCursor(type)
                }
            private val CLEAR_SCREEN_KEY_EVENT = TerminalKeyEvent.codepoint('L'.code, TerminalModifiers.CTRL)

            private fun cursorTimerDelay(settings: SwingSettings): Int = maxOf(MIN_TIMER_DELAY_MILLIS, settings.cursorBlinkMillis)

            private fun packCell(
                column: Int,
                row: Int,
            ): Long = (column.toLong() shl 32) or (row.toLong() and 0xffff_ffffL)
        }
    }
