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

import io.github.ketraterm.core.TerminalBuffers
import io.github.ketraterm.core.api.*
import io.github.ketraterm.host.*
import io.github.ketraterm.input.TerminalInputEncoders
import io.github.ketraterm.input.api.TerminalInputEncoder
import io.github.ketraterm.input.api.TerminalInputEncoderFactory
import io.github.ketraterm.input.api.TerminalKeyReportEncoder
import io.github.ketraterm.input.event.*
import io.github.ketraterm.input.policy.BackspacePolicy
import io.github.ketraterm.input.policy.PasteControlPolicy
import io.github.ketraterm.input.policy.TerminalInputPolicy
import io.github.ketraterm.parser.api.TerminalGraphicsOutputParser
import io.github.ketraterm.parser.api.TerminalOutputParser
import io.github.ketraterm.parser.api.TerminalOutputParserFactory
import io.github.ketraterm.parser.api.TerminalParsers
import io.github.ketraterm.protocol.*
import io.github.ketraterm.protocol.keyboard.KittyKeyboardProgressiveFlag
import io.github.ketraterm.render.api.*
import io.github.ketraterm.render.cache.TerminalRenderCache
import io.github.ketraterm.render.cache.TerminalRenderPublisher
import io.github.ketraterm.session.graphics.GraphicsDecoder
import io.github.ketraterm.transport.TerminalConnector
import io.github.ketraterm.transport.TerminalConnectorListener
import io.github.ketraterm.transport.checkBounds
import kotlinx.coroutines.*
import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.channels.consumeEach
import kotlinx.coroutines.flow.*
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.TimeSource

/**
 * Runtime terminal session that binds core, parser, input encoding, and a
 * transport connector.
 *
 * The connector owns transport threads. This session owns parser/core mutation
 * serialization and all host-bound write ordering.
 *
 * Ordinary input and core replies share a bounded 8 MiB byte queue. Paste and
 * text replacement retain their source and admission-time modes/policy for
 * background encoding, bounded to 16 operations and 16 * 1024 * 1024 combined
 * UTF-16/deletion units, including active work. One writer preserves order.
 * [submitInput] and [submitBytes] report admission, not transport completion; the
 * encoder interface methods discard that result. Queue
 * exhaustion or outbound worker failure closes the session with [failure]; closing a
 * session discards pending output. Custom encoders bind to session-owned mode
 * sources and output sinks through [TerminalInputEncoderFactory].
 * Unexpected cancellation in connector writes or bulk encoding also closes the
 * session without retrying potentially partial output, retaining the cause. Cancellation during
 * an already claimed shutdown preserves the first termination event.
 *
 * Closure freezes terminal state after already-admitted work and parser EOF finish.
 * Late input, policy/presentation setters and render requests are ignored; resize
 * throws [IllegalStateException]. Retained state remains readable, but no later
 * presentation mutation or publication is supported. Observe [state] reaching
 * [TerminalSessionState.Closed] to know final cleanup/publication has completed.
 *
 * A session publishes one active render viewport. Independently scrolling
 * views of the same session are unsupported: each new viewport request replaces
 * the previous request. Separate sessions are separate terminal pipelines.
 *
 * Shell metadata comes exclusively from the integration selected at construction.
 * With no integration, shell features are unavailable. Hosts can supply their own
 * model using [TerminalShellIntegrationFactory.host], or select an optional protocol
 * producer. Session closure stops observations without cancelling host-owned producers.
 *
 * Successful construction transfers exclusive access to the mutable terminal, parser,
 * response reader, connector, and render publisher to this session. Collaborators
 * must describe the same terminal pipeline and must not be shared with another
 * active session. Configure core state before construction; while the session is
 * open, use its synchronized settings, input, and frame APIs. Direct mutation or
 * frame reads through retained core references bypass that serialization.
 *
 * Startup, geometry, host-policy/presentation setters, clearing, and [close] are
 * synchronous operations for non-UI threads. They can wait for an active image
 * decode. Use [withMutationAdmission] to validate captured UI ownership after
 * that wait, and [requestClose] for nonblocking disposal. Frame reads and ordinary
 * input admission remain available while decoding.
 *
 * @property shellIntegrationState shared host-side prompt and command marker state.
 * @property workerDispatcher non-owned dispatcher used for session background work.
 * @property ioDispatcher non-owned dispatcher for connector writes, metadata queries, and clipboard providers.
 */
public class TerminalSession private constructor(
    private val terminal: TerminalBuffer,
    private val runtime: SessionRuntime,
    private val responseReader: TerminalHostResponseReader,
    private val connector: TerminalConnector,
    private val parser: TerminalOutputParser,
    private val inputEncoderFactory: TerminalInputEncoderFactory? = null,
    private val hyperlinkResolver: TerminalHyperlinkResolver = TerminalHyperlinkResolver.NONE,
    private val outboundWriteLock: Any = Any(),
    private val hostCommandAdapter: HostCommandAdapter? = null,
    private var inputPolicy: TerminalInputPolicy = TerminalInputPolicy(),
    private val workerDispatcher: CoroutineDispatcher = Dispatchers.Default,
    private val ioDispatcher: CoroutineDispatcher = Dispatchers.IO,
    startupCommand: TerminalStartupCommand? = null,
    private val cleanupDispatcher: CoroutineDispatcher = DEFAULT_CLEANUP_DISPATCHER,
) : TerminalConnectorListener,
    TerminalInputEncoder,
    TerminalInputState,
    TerminalRenderFrameReader,
    AutoCloseable {
    /**
     * Assembles a session around a caller-supplied parser and response reader.
     * The caller owns the parser's host-event wiring, including accepted shell
     * events if its selected producer interprets protocols. Use [create] for
     * standard parser assembly and automatic dispatch to that producer.
     * Host-owned models supplied through [TerminalShellIntegrationFactory.host]
     * need no parser callbacks.
     *
     * [terminal], [renderReader], [responseReader], and [parser] must operate on
     * the same core state; adapters around that state are permitted. The session
     * owns their exclusive runtime access, finalizes parser EOF, and closes the connector.
     * [renderPublisher] must have no other writer. [inputEncoderFactory] creates
     * separate admission and streaming encoders bound to session-owned output.
     * A supplied [hostCommandAdapter] must be the adapter used by [parser]; it
     * receives session host-policy, theme-palette, and Backarrow-default changes.
     * Custom parsers supplied without this adapter own their host-policy updates
     * and Backarrow-default mode-report wiring.
     * External image decoding requires both the adapter and a parser implementing
     * [TerminalGraphicsOutputParser]. Otherwise the supplied sink owns decoding.
     *
     * @param terminal exclusively owned mutable terminal state.
     * @param renderPublisher exclusively owned cache publisher for this terminal.
     * @param renderReader render projection of the same terminal state.
     * @param responseReader response channel of the same terminal state.
     * @param connector exclusively owned transport, closed with the session.
     * @param parser exclusively owned parser wired to this terminal's sink.
     * @param inputEncoderFactory independent admission/bulk encoder factory, or the built-in encoder when null.
     * @param hyperlinkResolver resolver for the parser's hyperlink registry.
     * @param hostCommandAdapter parser's adapter, or null for caller-owned policy wiring.
     * @param inputPolicy initial input-encoding policy.
     * @param workerDispatcher non-owned render, metadata and timeout dispatcher.
     * @param ioDispatcher non-owned dispatcher for potentially blocking connector writes and providers.
     * @param shellIntegration optional sole shell metadata producer.
     */
    public constructor(
        terminal: TerminalBuffer,
        renderPublisher: TerminalRenderPublisher,
        renderReader: TerminalRenderFrameReader,
        responseReader: TerminalHostResponseReader,
        connector: TerminalConnector,
        parser: TerminalOutputParser,
        inputEncoderFactory: TerminalInputEncoderFactory? = null,
        hyperlinkResolver: TerminalHyperlinkResolver = TerminalHyperlinkResolver.NONE,
        hostCommandAdapter: HostCommandAdapter? = null,
        inputPolicy: TerminalInputPolicy = TerminalInputPolicy(),
        workerDispatcher: CoroutineDispatcher = Dispatchers.Default,
        ioDispatcher: CoroutineDispatcher = Dispatchers.IO,
        shellIntegration: TerminalShellIntegrationFactory? = null,
    ) : this(
        terminal = terminal,
        renderPublisher = renderPublisher,
        renderReader = renderReader,
        responseReader = responseReader,
        connector = connector,
        parser = parser,
        inputEncoderFactory = inputEncoderFactory,
        hyperlinkResolver = hyperlinkResolver,
        hostCommandAdapter = hostCommandAdapter,
        inputPolicy = inputPolicy,
        workerDispatcher = workerDispatcher,
        ioDispatcher = ioDispatcher,
        shellIntegration = shellIntegration,
        cleanupDispatcher = DEFAULT_CLEANUP_DISPATCHER,
    )

    /**
     * Assembles a session around a caller-supplied parser and response reader.
     * The caller owns the parser's host-event wiring, including accepted shell
     * events if its selected producer interprets protocols. Use [create] for
     * standard parser assembly and automatic dispatch to that producer.
     * Host-owned models supplied through [TerminalShellIntegrationFactory.host]
     * need no parser callbacks.
     *
     * [terminal], [renderReader], [responseReader], and [parser] must operate on
     * the same core state; adapters around that state are permitted. The session
     * owns their exclusive runtime access, finalizes parser EOF, and closes the connector.
     * [renderPublisher] must have no other writer. [inputEncoderFactory] creates
     * separate admission and streaming encoders bound to session-owned output.
     * A supplied [hostCommandAdapter] must be the adapter used by [parser]; it
     * receives session host-policy, theme-palette, and Backarrow-default changes.
     * Custom parsers supplied without this adapter own their host-policy updates
     * and Backarrow-default mode-report wiring.
     * External image decoding requires both the adapter and a parser implementing
     * [TerminalGraphicsOutputParser]. Otherwise the supplied sink owns decoding.
     *
     * @param terminal exclusively owned mutable terminal state.
     * @param renderPublisher exclusively owned cache publisher for this terminal.
     * @param renderReader render projection of the same terminal state.
     * @param responseReader response channel of the same terminal state.
     * @param connector exclusively owned transport, closed with the session.
     * @param parser exclusively owned parser wired to this terminal's sink.
     * @param inputEncoderFactory independent admission/bulk encoder factory, or the built-in encoder when null.
     * @param hyperlinkResolver resolver for the parser's hyperlink registry.
     * @param hostCommandAdapter parser's adapter, or null for caller-owned policy wiring.
     * @param inputPolicy initial input-encoding policy.
     * @param workerDispatcher non-owned render, metadata and timeout dispatcher.
     * @param ioDispatcher non-owned dispatcher for potentially blocking connector writes and providers.
     * @param shellIntegration optional sole shell metadata producer.
     * @param cleanupDispatcher non-owned blocking cleanup dispatcher, independent of connector writes and off UI threads.
     */
    public constructor(
        terminal: TerminalBuffer,
        renderPublisher: TerminalRenderPublisher,
        renderReader: TerminalRenderFrameReader,
        responseReader: TerminalHostResponseReader,
        connector: TerminalConnector,
        parser: TerminalOutputParser,
        inputEncoderFactory: TerminalInputEncoderFactory? = null,
        hyperlinkResolver: TerminalHyperlinkResolver = TerminalHyperlinkResolver.NONE,
        hostCommandAdapter: HostCommandAdapter? = null,
        inputPolicy: TerminalInputPolicy = TerminalInputPolicy(),
        workerDispatcher: CoroutineDispatcher = Dispatchers.Default,
        ioDispatcher: CoroutineDispatcher = Dispatchers.IO,
        shellIntegration: TerminalShellIntegrationFactory? = null,
        cleanupDispatcher: CoroutineDispatcher,
    ) : this(
        terminal,
        SessionRuntime(renderReader, renderPublisher, shellIntegration),
        responseReader,
        connector,
        parser,
        inputEncoderFactory,
        hyperlinkResolver,
        Any(),
        hostCommandAdapter,
        inputPolicy,
        workerDispatcher,
        ioDispatcher,
        cleanupDispatcher = cleanupDispatcher,
    )

    /**
     * Borrows the latest copied render cache, or returns null before first publication.
     *
     * Safe from any thread, including after closure; this does not request a new frame.
     * The callback may read/copy borrowed primitive planes but must not mutate or retain
     * the cache or its arrays. It must not close the session or reenter its mutation or
     * publication APIs. Failures and non-local returns release the lease before escaping.
     * A null result can also be the callback's own result. No lease or callback object is
     * allocated for an inlined call; the publisher remains owned exclusively by session.
     */
    public inline fun <T> readPublishedFrame(block: (TerminalRenderCache) -> T): T? {
        val cache = acquirePublishedFrame() ?: return null
        try {
            return block(cache)
        } finally {
            releasePublishedFrame(cache)
        }
    }

    @PublishedApi
    @JvmSynthetic
    internal fun acquirePublishedFrame(): TerminalRenderCache? = runtime.publisher.acquireFrontLease()

    @PublishedApi
    @JvmSynthetic
    internal fun releasePublishedFrame(cache: TerminalRenderCache): Unit = runtime.publisher.releaseFrontLease(cache)

    /** Bounded projection supplied by the selected shell producer, or an empty model when absent. */
    public val shellIntegrationState: TerminalShellIntegrationView get() = runtime.shellState

    /**
     * Immutable startup expectation supplied by the selected shell producer.
     * True permits reserving prompt presentation space before metadata arrives;
     * false means no expectation was supplied, including sessions without a producer.
     * This does not report current prompt readiness or identify a running shell.
     */
    public val promptMarkersExpected: Boolean = runtime.shellIntegration?.promptMarkersExpected == true
    private val renderReader: TerminalRenderFrameReader get() = runtime.reader
    private val pendingRenderRequest = AtomicLong(packRenderRequest(scrollbackOffset = 0, viewportRows = 0))
    private val pendingRenderGeneration = AtomicLong(0)

    private val mutationLock: Any get() = runtime.mutationLock
    private val mutationAdmission = Any()
    private val graphicsParser = if (hostCommandAdapter != null) parser as? TerminalGraphicsOutputParser else null
    private val graphicsDecoder = GraphicsDecoder()
    private var processingOutput = false
    private var resizePending = false // Protected by mutationLock; core may precede connector completion.
    private var resizeReportPending = false // A failed resize discarded a subscribed report.
    private var resizeSequence = 0L // Protected by mutationLock; advances only when a resize applies a grid change.
    private val connectorLifecycleLock = Any()
    private var startAttempted = false
    private val closingEvent = AtomicReference<TerminalSessionCloseEvent?>(null)
    private val startupSubmission = startupCommand?.let(::StartupCommandSubmission)

    /** Retained startup submission outcome, or null when no command was configured. */
    public val startupCommandStatus: StateFlow<TerminalStartupCommandStatus>?
        get() = startupSubmission?.status
    private val responseScratch = ByteArray(RESPONSE_BUFFER_SIZE)
    private val synchronizedTimeoutJob = AtomicReference<Job?>(null)
    private val renderRequests = Channel<Unit>(Channel.CONFLATED)
    private val immediateRenderRequests = Channel<Unit>(Channel.CONFLATED)
    private val sessionJob = SupervisorJob()
    private val sessionScope =
        CoroutineScope(
            sessionJob +
                workerDispatcher +
                CoroutineName("terminal-session-${SESSION_COUNTER.getAndIncrement()}"),
        )
    private val outboundWriter = OutboundWriter(connector, outboundWriteLock)
    private val editContextOwner = Any()
    private var inputRevision = 0L // Protected by outboundWriteLock.
    private var geometryRevision = 0L // Protected by mutationLock; explicit resize and local clear.
    private var trackedKeyboardModes: TerminalKeyboardModeSnapshot? = null // Protected by outboundWriteLock.
    private val inputEncoder =
        createInputEncoder(
            object : TerminalInputState {
                override fun getInputModeBits(): Long {
                    check(Thread.holdsLock(outboundWriteLock)) { "Modes are available only during input encoding" }
                    return trackedKeyboardModes?.bits ?: terminal.getInputModeBits()
                }

                override fun getKeyboardModeSnapshot(): TerminalKeyboardModeSnapshot {
                    check(Thread.holdsLock(outboundWriteLock)) { "Modes are available only during input encoding" }
                    return trackedKeyboardModes ?: terminal.getKeyboardModeSnapshot()
                }
            },
            object : SessionTerminalHostOutput() {
                override fun writeBytes(
                    bytes: ByteArray,
                    offset: Int,
                    length: Int,
                ) {
                    check(Thread.holdsLock(outboundWriteLock)) { "Output is available only during input encoding" }
                    outboundWriter.append(bytes, offset, length)
                }
            },
            inputPolicy,
        )
    private val trackedKeyboardInput =
        TrackedKeyboardInput(
            encodePress = { event, modes ->
                withTrackedKeyboardModes(modes) {
                    if (inputEncoder is TerminalKeyReportEncoder) {
                        inputEncoder.encodeKeyPress(event)
                    } else {
                        inputEncoder.encodeKey(event)
                        TerminalKeyReportEncoder.KeyReport(inputEncoder::encodeKey)
                    }
                }
            },
            encodePhase = { report, event, modes ->
                withTrackedKeyboardModes(modes) { report.encodePhase(event) }
            },
        )

    private inline fun <T> withTrackedKeyboardModes(
        modes: TerminalKeyboardModeSnapshot,
        encode: () -> T,
    ): T {
        val previous = trackedKeyboardModes
        trackedKeyboardModes = modes
        return try {
            encode()
        } finally {
            trackedKeyboardModes = previous
        }
    }

    // Only the outbound worker uses this mode word, encoder, and its scratch.
    private var bulkInputModes = TerminalKeyboardModeSnapshot(0L)
    private val streamingOutput =
        object : SessionTerminalHostOutput() {
            override fun writeBytes(
                bytes: ByteArray,
                offset: Int,
                length: Int,
            ) {
                if (isSessionClosed()) throw CancellationException("Terminal session closed")
                check(state.value === TerminalSessionState.Running) { "Output is unavailable before session start" }
                sessionJob.ensureActive()
                connector.write(bytes, offset, length)
            }
        }
    private var clipboardReads: ClipboardReadHandler? = null
    private var kittyClipboard: KittyClipboardHandler? = null
    private val glyphProtocol = GlyphProtocolHandler()
    private val glyphReplyOutput =
        object : SessionTerminalHostOutput() {
            override fun writeBytes(
                bytes: ByteArray,
                offset: Int,
                length: Int,
            ) {
                outboundWriter.submit { outboundWriter.append(bytes, offset, length) }
            }
        }
    private val bulkInputEncoder =
        createInputEncoder(
            object : TerminalInputState {
                override fun getInputModeBits(): Long {
                    check(state.value === TerminalSessionState.Running) { "Modes are unavailable before session start" }
                    return bulkInputModes.bits
                }

                override fun getKeyboardModeSnapshot(): TerminalKeyboardModeSnapshot {
                    check(state.value === TerminalSessionState.Running) { "Modes are unavailable before session start" }
                    return bulkInputModes
                }
            },
            streamingOutput,
            inputPolicy,
        ).also {
            require(it !== inputEncoder) { "inputEncoderFactory must create independent encoder instances" }
        }

    private fun createInputEncoder(
        modes: TerminalInputState,
        output: io.github.ketraterm.protocol.host.TerminalHostOutput,
        policy: TerminalInputPolicy,
    ): TerminalInputEncoder = inputEncoderFactory?.create(modes, output, policy) ?: TerminalInputEncoders.create(modes, output, policy)

    private val progressTracker = TerminalProgressTracker(sessionScope)

    private val mutableState = MutableStateFlow<TerminalSessionState>(TerminalSessionState.Created)
    private val mutableRenderGeneration = runtime.renderGeneration

    /**
     * Lifecycle state retained for current and future collectors. Closed is
     * published after cleanup and the final frame publication attempt, so a
     * successful final frame is available to both early and late observers.
     */
    public val state: StateFlow<TerminalSessionState> = mutableState.asStateFlow()

    /**
     * Retained OSC 9;4 progress from the standard [create] pipeline, initially
     * [TerminalProgress.HIDDEN]. Safe to read or collect from any thread.
     * Updates are conflated state, not an event log; consumers own collection.
     * No shell integration or render subscription is required.
     *
     * [HostPolicy.progressPolicy] authorizes these presentation hints. Explicit hide, RIS,
     * progress-permission revocation, and session closure clear them. Active progress
     * expires after five minutes without an accepted report, including when no
     * one collects this flow; identical reports renew that timeout. The timeout
     * uses monotonic elapsed time independently of the wall clock.
     *
     * The flow does not complete on closure. Caller-assembled parsers do not
     * automatically feed this state; their host-event wiring remains host-owned.
     */
    public val progress: StateFlow<TerminalProgress> = progressTracker.progress

    /**
     * Immutable OSC 7501 records from the standard [create] pipeline, newest first,
     * with application identifiers resolved through each record's ancestors.
     * Reported titles and messages are untrusted plain text.
     *
     * The snapshot is safe to read or collect from any thread. Updates can be
     * conflated. Prompt start and closure discard idle, working, and blocked
     * records. Hard reset and progress-permission revocation clear all records.
     * Completed records remain readable after closure, and the flow stays open.
     */
    public val programStatuses: StateFlow<List<TerminalProgramStatus>> = runtime.programStatus.statuses

    /**
     * Best-effort foreground executable name, or `null` when unavailable.
     *
     * OS queries run once per second on the I/O dispatcher, only while collected.
     * Collectors share one tracker; no work is tied to rendering or terminal output.
     * Session closure cancels tracking and clears the retained name. Consumers own
     * their collection lifetime; this state flow does not complete on closure.
     */
    public val foregroundProcessName: StateFlow<String?> by lazy {
        ForegroundProcessTracker(sessionScope, connector::foregroundProcessName, ioDispatcher).name
    }

    /**
     * Latest successfully published render generation, or `-1` before the
     * first frame is available.
     */
    public val renderGeneration: StateFlow<Long> = mutableRenderGeneration.asStateFlow()

    /**
     * Current OSC 22 pointer override, or null for host defaults.
     * Safe from any thread; closed sessions and custom pipelines without a
     * [HostCommandAdapter] expose no override. Updated presentation is observed
     * with render publication, including output that changes only host metadata.
     */
    public val pointerShape: TerminalPointerShape?
        get() = if (isSessionClosed()) null else hostCommandAdapter?.pointerShape

    /**
     * Revision of the active shell command line, tracked only while collected.
     *
     * Collectors share one tracker running on the session worker dispatcher,
     * independently of render publication. Tracking buffers are allocated on
     * subscription and released when the last collector leaves. Merely reading
     * [StateFlow.value] does not start tracking.
     *
     * The value is `-1` before an active command line is observed and
     * resets to `-1` when tracking stops. A new subscription samples the latest
     * available context without waiting for more terminal output.
     *
     * The selected integration supplies changes. Host-owned editing state does
     * not wait for rendering or require reading the grid.
     *
     * Nonnegative values identify changes in command text, cursor offset/anchor,
     * snapshot availability, or the producer's prompt and editing capabilities. For provisional
     * snapshots, relevant visible suffix text and layout also participate even when the prefix is unchanged.
     * Treat values as opaque revisions;
     * intermediate changes may be conflated. Consumers should debounce this
     * signal and call [activeShellCommandLine] when they need a command snapshot.
     * Session closure cancels tracking; collectors own their collection lifetime.
     */
    public val activeShellCommandLineRevision: StateFlow<Long> by lazy {
        (runtime.shellIntegration?.commandLineChanges ?: emptyFlow()).stateIn(
            scope = sessionScope,
            started = SharingStarted.WhileSubscribed(replayExpirationMillis = 0),
            initialValue = NO_SHELL_COMMAND_LINE_REVISION,
        )
    }

    internal val isCoroutineScopeActive: Boolean
        get() = sessionJob.isActive

    private val inputAdmissions = MutableSharedFlow<Unit>(extraBufferCapacity = 1, onBufferOverflow = BufferOverflow.DROP_OLDEST)

    /**
     * Conflated opportunities to retry [captureCommandEdit], including an initial sample.
     * Observes input admission, output publication, producer revisions, outbound write retirement, and lifecycle.
     * A wakeup neither guarantees capture will succeed nor invalidates a retained edit context;
     * callers must perform the atomic capture or admission check again. In particular, a native
     * query's own write retirement must not cancel that query. Writer idleness is not shell acknowledgement.
     * Collectors own cancellation and should stop waiting when [isClosed] becomes true.
     */
    public val commandEditChanges: Flow<Unit> by lazy {
        merge<Any>(inputAdmissions, renderGeneration, activeShellCommandLineRevision, outboundWriter.idleRevision, state).map { }.conflate()
    }

    private val outboundJob: Job

    init {
        outboundJob =
            sessionScope.launch(ioDispatcher, start = CoroutineStart.LAZY) {
                try {
                    outboundWriter.run()
                } catch (cancelled: CancellationException) {
                    // Only session termination may stop this essential worker without failure.
                    if (!isSessionClosed()) failWrite(cancelled)
                    throw cancelled
                } catch (failure: Throwable) {
                    failWrite(failure)
                    if (failure is Error) throw failure
                }
            }
        sessionScope.launch {
            renderRequests.consumeEach {
                drainRenderRequests()
            }
        }
        if (startupSubmission != null) {
            sessionScope.launch {
                combine(checkNotNull(runtime.shellIntegration).promptReady, state, startupSubmission.status) { ready, lifecycle, status ->
                    Triple(ready, lifecycle, status)
                }.takeWhile { (_, _, status) -> status == TerminalStartupCommandStatus.WAITING }
                    .collect { (promptReady, lifecycle, _) ->
                        val ready = promptReady && lifecycle == TerminalSessionState.Running
                        if (ready) {
                            try {
                                submitStartupCommand()
                            } catch (failure: OutboundCapacityException) {
                                failWrite(failure)
                            }
                        }
                    }
            }
        }
    }

    /**
     * Returns true after either local shutdown, remote closure, or transport
     * failure has made the session unable to accept more input.
     * This becomes true when shutdown starts; [state] reaches Closed after cleanup.
     */
    public val isClosed: Boolean
        get() = isSessionClosed()

    /**
     * Remote process exit code after [onClosed] receives one.
     */
    public val exitCode: Int?
        get() = (state.value as? TerminalSessionState.Closed)?.event?.exitCode

    /**
     * The first startup, transport, outbound worker, or cleanup failure. An initiating
     * failure is available as soon as shutdown begins; cleanup failures are retained
     * before [state] reaches [TerminalSessionState.Closed]. Null means no known failure.
     */
    public val failure: Throwable?
        get() = closingEvent.get()?.failure

    /**
     * Resolves a primitive render-frame hyperlink id to a target URI.
     *
     * UI components call this from explicit user activation paths after reading
     * [TerminalRenderCache.hyperlinkIds]. The lookup is outside the paint loop
     * and returns `null` when metadata is unavailable or was evicted by policy.
     *
     * @param hyperlinkId cell hyperlink id; `0` means no hyperlink.
     * @return target URI, or `null` if none.
     */
    public fun hyperlinkUri(hyperlinkId: Int): String? = synchronized(mutationLock) { hyperlinkResolver.uriForHyperlinkId(hyperlinkId) }

    /**
     * Runs captured host work only if its owner is still current at mutation admission.
     * This synchronous boundary can wait for graphics decoding; call it off UI threads.
     * Nested session setters share the admission. Frame reads and input do not wait
     * for this gate. The callbacks must be prompt, must not access UI state, and must
     * never wait for UI work or close the session.
     *
     * @param isCurrent thread-safe validity check evaluated after acquiring admission.
     * @param action captured host mutations executed in order when still current.
     * @return the action result, or null when closed or no longer current.
     * @throws IllegalStateException on output reentry or callback reentry that would invert lock order.
     */
    public fun <T> withMutationAdmission(
        isCurrent: () -> Boolean,
        action: () -> T,
    ): T? {
        checkAdmissionReentry()
        return synchronized(mutationAdmission) {
            check(!processingOutput) { "Output callbacks must not reenter session mutation" }
            if (isSessionClosed() || !isCurrent()) null else action()
        }
    }

    private fun checkAdmissionReentry() {
        check(!Thread.holdsLock(mutationLock) || Thread.holdsLock(mutationAdmission)) {
            "Frame callbacks must not reenter session mutation"
        }
    }

    private inline fun <T> mutate(action: () -> T): T {
        checkAdmissionReentry()
        return synchronized(mutationAdmission) {
            // Accepted host requests (such as CSI 8 resize) may synchronously map
            // back to a setter while their ingress thread already owns both locks.
            synchronized(mutationLock) { action() }
        }
    }

    /** Current immutable effective palette, read under the session mutation lock. */
    public val palette: TerminalColorPalette
        get() = synchronized(mutationLock) { terminal.palette }

    /** Detached durable mode state, sampled under session serialization and readable after closure. */
    public val modeSnapshot: TerminalModeSnapshot
        get() = synchronized(mutationLock) { terminal.getModeSnapshot() }

    /**
     * Returns one coherent primitive snapshot of input modes under session
     * serialization, without allocation. The retained modes remain readable
     * after closure through [TerminalInputState]'s decoding helpers.
     */
    override fun getInputModeBits(): Long = synchronized(mutationLock) { terminal.getInputModeBits() }

    override fun getKeyboardModeSnapshot(): TerminalKeyboardModeSnapshot = synchronized(mutationLock) { terminal.getKeyboardModeSnapshot() }

    /**
     * Records host window minimization for terminal window reports; ignored after closure.
     * Synchronous mutation admission requires a non-UI caller.
     *
     * @param minimized whether the owning host window is minimized.
     */
    public fun setWindowMinimized(minimized: Boolean) {
        mutate {
            if (!isSessionClosed()) terminal.setWindowMinimized(minimized)
        }
    }

    /**
     * Returns the latest recorded current-working-directory URI.
     *
     * The selected integration owns directory metadata. Raw OSC callbacks do
     * not modify a host-owned model.
     *
     * @return absolute `file://` URI reported by the shell or host, or `null`
     *   before one is recorded.
     */
    public fun currentWorkingDirectoryUri(): String? = shellIntegrationState.currentWorkingDirectoryUri()

    /**
     * Returns the active shell command-line snapshot, or `null` after closure
     * or when the selected producer cannot capture an editing context.
     *
     * The selected integration is authoritative, including `null`. A host
     * snapshot is read directly; a protocol producer may reconstruct bounded
     * text from the grid. Hosts must keep UTF-16 offsets and live-grid anchors
     * current after corresponding output and geometry changes.
     * Check [TerminalShellCommandLineSnapshot.requiresShellConfirmation] before
     * using provisional text for suggestions or edits.
     *
     * @return active command-line snapshot, or `null` when unavailable.
     */
    public fun activeShellCommandLine(): TerminalShellCommandLineSnapshot? {
        if (isSessionClosed()) return null
        val snapshot = runtime.shellIntegration?.activeCommandLine()
        return if (isSessionClosed()) null else snapshot
    }

    /**
     * Captures the tail of a completed command's retained output through the selected producer.
     *
     * Returns null for unavailable, unfinished, unknown or evicted command ranges, unsupported
     * producers, or a partial output batch. Retained output can still be read after closure.
     * The standard host and OSC producers read primary-buffer rows and return null on the alternate screen.
     * Missing output is never inferred to be empty. Inspect both result flags before treating text
     * as complete; rendered output does not separate stdout from stderr or preserve overwritten text.
     *
     * This synchronous read serializes with terminal mutation. Call off the EDT and outside borrowed
     * render-frame/cache callbacks. No input is sent. Providers own extraction and metadata consistency.
     *
     * @param recordId command identifier from [shellIntegrationState].
     * @param maxChars positive UTF-16 code-unit limit; stored graphemes are kept whole.
     * @param maxRows positive limit on physical output rows copied from the end of the range.
     * @throws IllegalArgumentException if either limit is nonpositive, even when output is unavailable.
     */
    @JvmOverloads
    public fun commandOutputText(
        recordId: Int,
        maxChars: Int = 32_768,
        maxRows: Int = 256,
    ): TerminalCommandOutputText? {
        require(maxChars > 0) { "maxChars must be positive" }
        require(maxRows > 0) { "maxRows must be positive" }
        return synchronized(mutationLock) {
            if (processingOutput) return@synchronized null
            val integration = runtime.shellIntegration ?: return@synchronized null
            val revision = integration.state.revision.value
            val result = integration.commandOutputText(recordId, maxChars, maxRows)
            result.takeIf { revision == integration.state.revision.value }
        }
    }

    /**
     * Captures a conditional-edit context from the selected authoritative shell
     * producer. Returns null before start, during shutdown or output processing, while the writer has
     * pending/active work, when editing is unavailable, or for a producer without
     * atomic revision support (including the legacy StateFlow-only host factory).
     *
     * Capture at request time, before asynchronous suggestion work. The host must
     * publish unavailable editing state while its own pending input makes the
     * model untrustworthy; queue idleness is not acknowledgement by a remote shell.
     * A snapshot marked [TerminalShellCommandLineSnapshot.requiresShellConfirmation]
     * can be captured for a native query, but cannot admit edits until that query confirms it.
     * Capture also marks a complete screen observation this way when a previous native query
     * left its editor state without a verified receipt.
     *
     * @throws IllegalArgumentException if the producer's prefix-reset sequence contains more than four keys.
     */
    public fun captureCommandEdit(): TerminalCommandEditContext? =
        synchronized(mutationLock) {
            if (processingOutput) return@synchronized null
            val integration = runtime.shellIntegration ?: return@synchronized null
            integration.withCommandLine { revision, snapshot ->
                synchronized(outboundWriteLock) {
                    if (!isAcceptingInput() || snapshot == null || !outboundWriter.isIdle()) {
                        null
                    } else {
                        val expected =
                            TerminalCommandEditContext(
                                commandLine = snapshot,
                                prefixResetKeys = integration.commandLinePrefixResetKeys,
                                owner = editContextOwner,
                                inputRevision = inputRevision,
                                observationRevision = integration.commandLineObservationRevision,
                                geometryRevision = geometryRevision,
                                shellRevision = revision,
                            )
                        val channel = runtime.shellCompletion
                        if (snapshot.requiresShellConfirmation || !channel.requiresConfirmation(expected) || channel.permits(expected)) {
                            expected
                        } else {
                            TerminalCommandEditContext(
                                commandLine = snapshot.copy(requiresShellConfirmation = true),
                                prefixResetKeys = expected.prefixResetKeys,
                                owner = expected.owner,
                                inputRevision = expected.inputRevision,
                                observationRevision = expected.observationRevision,
                                geometryRevision = expected.geometryRevision,
                                shellRevision = expected.shellRevision,
                            )
                        }
                    }
                }
            }
        }

    /**
     * Waits for the producer to report [commandText] after a nonempty conditional input admitted
     * with [expected]. Writer idleness alone is insufficient: the full text and end cursor must
     * match, and the new context must not require native confirmation. Returns null if no such
     * admission exists or intervening input, geometry, shell metadata, or shutdown invalidates it.
     * Cancellation of [expected] after admission does not retract its receipt.
     *
     * This sends no input and never reuses the consumed editing authority. The caller owns the
     * wait's coroutine lifetime; an unacknowledged edit can wait indefinitely. Revalidate the
     * returned context before use, just as with [captureCommandEdit].
     */
    public suspend fun awaitCommandEditAfterInput(
        expected: TerminalCommandEditContext,
        commandText: String,
    ): TerminalCommandEditContext? {
        val integration = runtime.shellIntegration ?: return null
        var result: TerminalCommandEditContext? = null
        merge(commandEditChanges, integration.state.revision).first {
            synchronized(mutationLock) {
                val valid =
                    synchronized(outboundWriteLock) {
                        expected.owner === editContextOwner &&
                            expected.admittedInputRevision != null &&
                            expected.admittedInputRevision == inputRevision &&
                            expected.geometryRevision == geometryRevision &&
                            expected.admittedMetadataRevision == integration.state.revision.value &&
                            isAcceptingInput()
                    }
                if (!valid) return@synchronized true
                val next = captureCommandEdit() ?: return@synchronized false
                if (next.inputRevision != expected.admittedInputRevision ||
                    expected.admittedMetadataRevision != integration.state.revision.value
                ) {
                    next.cancel()
                    return@synchronized true
                }
                if (next.commandLine.commandText == commandText &&
                    next.commandLine.cursorOffset == commandText.length &&
                    (next.shellRevision != expected.shellRevision || next.observationRevision != expected.observationRevision) &&
                    !next.commandLine.requiresShellConfirmation &&
                    next.prefixResetKeys == expected.prefixResetKeys
                ) {
                    result = next
                    true
                } else {
                    next.cancel()
                    false
                }
            }
        }
        return result
    }

    /**
     * Whether [expected] still represents a viable editing request, without sending input.
     * Native-confirmed or pending buffers survive repainting. Provisional buffers with a ready
     * native hook remain viable until confirmation; this does not authorize their edits.
     * Other contexts require an unchanged screen observation. A current request may still need
     * native proof after invoking a custom completer. Final admission always rechecks.
     */
    public fun isCommandEditCurrent(expected: TerminalCommandEditContext): Boolean =
        synchronized(mutationLock) {
            val integration = runtime.shellIntegration ?: return@synchronized false
            integration.withCommandLine { revision, snapshot ->
                synchronized(outboundWriteLock) {
                    if (!isAcceptingInput() || !commandEditAuthorityIsCurrent(expected, revision, integration.commandLinePrefixResetKeys)) {
                        false
                    } else {
                        val channel = runtime.shellCompletion
                        channel.permits(expected) ||
                            channel.isConfirming(expected) ||
                            expected.commandLine.requiresShellConfirmation &&
                            channel.isReady ||
                            !channel.requiresConfirmation(expected) &&
                            commandObservationIsCurrent(expected, integration, snapshot)
                    }
                }
            } == true
        }

    /**
     * Builds detached render cells for an append-only suffix using the terminal's parser and width
     * policy. Returns null for invalid text, stale/unconfirmed edits, a non-end cursor, unsupported
     * screen state, or a suffix that changes the preceding grapheme. Text must be single-line,
     * control-free, well-formed UTF-16 and at most 16,384 code units. Layout clips at the bottom
     * without scrolling. The caller owns the returned mutable cache; it never contains live cells.
     *
     * This cold-path operation serializes with mutation. Capture before painting; presentation must
     * independently check occupancy, viewport eligibility and freshness. No input is sent.
     */
    public fun captureCommandSuffixPreview(
        expected: TerminalCommandEditContext,
        suffix: String,
    ): TerminalRenderCache? {
        if (!CommandSuffixPreview.validText(suffix)) return null
        return synchronized(mutationLock) {
            if (processingOutput ||
                !isCommandEditCurrent(expected) ||
                expected.commandLine.requiresShellConfirmation ||
                expected.commandLine.cursorOffset != expected.commandLine.commandText.length ||
                runtime.shellIntegration?.state?.hasRunningCommand() != false
            ) {
                return@synchronized null
            }
            val modes = terminal.getModeSnapshot()
            if (modes.isOriginMode || modes.isLeftRightMarginMode || !modes.isAutoWrap) return@synchronized null
            var result: TerminalRenderCache? = null
            renderReader.readRenderFrame { frame ->
                if (frame.activeBuffer == TerminalRenderBufferKind.PRIMARY &&
                    frame.hasFullScreenMargins &&
                    frame.cursor.row == expected.commandLine.cursorRow &&
                    (
                        frame.cursor.column == expected.commandLine.cursorColumn ||
                            frame.cursorPendingWrap &&
                            expected.commandLine.cursorColumn == frame.columns
                    )
                ) {
                    result = CommandSuffixPreview.capture(frame, suffix, modes.treatAmbiguousAsWide)
                }
            }
            result.takeIf { isCommandEditCurrent(expected) }
        }
    }

    private fun commandEditAuthorityIsCurrent(
        expected: TerminalCommandEditContext,
        shellRevision: Long,
        prefixResetKeys: List<TerminalKeyEvent>,
    ): Boolean =
        expected.owner === editContextOwner &&
            !expected.isCancelled &&
            expected.inputRevision == inputRevision &&
            expected.geometryRevision == geometryRevision &&
            expected.shellRevision == shellRevision &&
            expected.prefixResetKeys == prefixResetKeys

    private fun commandObservationIsCurrent(
        expected: TerminalCommandEditContext,
        integration: TerminalShellIntegration,
        snapshot: TerminalShellCommandLineSnapshot?,
    ): Boolean =
        !processingOutput && expected.observationRevision == integration.commandLineObservationRevision && expected.commandLine == snapshot

    /**
     * Whether the running session's producer has announced a native completion hook.
     * Readiness does not reserve a query slot or guarantee that a later request can be admitted.
     */
    public val shellCompletionAvailable: Boolean
        get() = synchronized(mutationLock) { isAcceptingInput() && runtime.shellCompletion.isReady }

    /**
     * Immutable command inventories published by the shell; null means no producer.
     * Pending/failed discovery has an explicit status. Snapshots describe prompt-time
     * availability, carry no edit authority, and do not imply interactive argument
     * completion. Session closure publishes null. Reading/subscribing sends no input.
     */
    public val shellCommandInventory: StateFlow<TerminalShellCommandInventory?>
        get() = runtime.shellCompletion.commands

    /**
     * Queries the selected producer's live native completer for an exact buffer and UTF-16 cursor.
     * One wire query may be in flight. Concurrent callers for the same buffer share its result;
     * cancelling one caller does not cancel the others. Unsupported, stale, failed, or timed-out requests return null.
     * After the last caller cancels, the wire slot stays reserved until the reply or prompt invalidation.
     * A different-buffer request waits for retirement within its own timeout, then revalidates the current buffer.
     * A verified non-editing exchange preserves edit contexts across repainting and unrelated metadata;
     * editing input, authoritative producer updates, and explicit geometry changes revoke that authority.
     * Provisional snapshots reuse that verified result while their exact context remains current,
     * so confirmation and candidate collection do not invoke the native completer twice.
     * The ten-second deadline allows cold native module discovery; callers can cancel earlier.
     */
    public suspend fun requestShellCompletions(
        commandLine: String,
        cursorOffset: Int,
    ): TerminalShellCompletionResult? {
        currentCoroutineContext().ensureActive()
        return withTimeoutOrNull(10_000.milliseconds) { awaitShellCompletions(commandLine, cursorOffset) }
    }

    /**
     * Queries native completions only for this session's uncancelled [expected] context and verifies
     * that the reply preserves that original edit authority before returning candidates.
     * Uses the same query sharing and deadline as the command-line overload.
     *
     * Screen observations may change while the shell computes the result. Only the native editor's
     * exact buffer and cursor confirm the request; intervening editing input, producer authority,
     * geometry changes, or cancellation still reject it. Final edits must still pass [submitInput].
     */
    public suspend fun requestShellCompletions(expected: TerminalCommandEditContext): TerminalShellCompletionResult? =
        requestShellCompletions(expected, confirmationOnly = false)

    /**
     * Confirms the exact native editor buffer and cursor captured by [expected].
     * Capable producers use a buffer-only request without invoking candidate completers;
     * other producers fall back to a full native completion request. Returns false for
     * unsupported, stale, failed or timed-out requests. Confirmation never replaces the
     * original editing context or authorizes a different buffer.
     */
    public suspend fun confirmCommandEdit(expected: TerminalCommandEditContext): Boolean =
        requestShellCompletions(expected, confirmationOnly = true) != null

    private suspend fun requestShellCompletions(
        expected: TerminalCommandEditContext,
        confirmationOnly: Boolean,
    ): TerminalShellCompletionResult? {
        currentCoroutineContext().ensureActive()
        if (expected.owner !== editContextOwner || expected.isCancelled) return null
        val result =
            withTimeoutOrNull(10_000.milliseconds) {
                awaitShellCompletions(expected.commandLine.commandText, expected.commandLine.cursorOffset, expected, confirmationOnly)
            } ?: return null
        currentCoroutineContext().ensureActive()
        val confirmed =
            synchronized(mutationLock) {
                val integration = runtime.shellIntegration ?: return@synchronized false
                integration.withCommandLine { revision, _ ->
                    synchronized(outboundWriteLock) {
                        isAcceptingInput() &&
                            commandEditAuthorityIsCurrent(expected, revision, integration.commandLinePrefixResetKeys) &&
                            runtime.shellCompletion.permits(expected)
                    }
                } == true
            }
        return result.takeIf { confirmed }
    }

    private suspend fun awaitShellCompletions(
        commandLine: String,
        cursorOffset: Int,
        original: TerminalCommandEditContext? = null,
        confirmationOnly: Boolean = false,
    ): TerminalShellCompletionResult? {
        while (true) {
            var confirmedResult: TerminalShellCompletionResult? = null
            var retiring: Deferred<Unit>? = null
            var waitingForAdmission = false
            val query =
                try {
                    synchronized(mutationLock) {
                        if (!isAcceptingInput()) return@synchronized null
                        val channel = runtime.shellCompletion
                        retiring = channel.pending?.retired
                        if (processingOutput) {
                            waitingForAdmission = true
                            return@synchronized null
                        }
                        val integration = runtime.shellIntegration ?: return@synchronized null
                        integration.withCommandLine { revision, snapshot ->
                            synchronized(outboundWriteLock) {
                                if (!isAcceptingInput()) return@synchronized null
                                if (original == null) {
                                    confirmedResult =
                                        channel.confirmedResult(
                                            commandLine,
                                            cursorOffset,
                                            inputRevision,
                                            geometryRevision,
                                            revision,
                                            integration.commandLinePrefixResetKeys,
                                        )
                                    if (confirmedResult != null) return@synchronized null
                                }
                                val expected =
                                    if (original != null) {
                                        if (!commandEditAuthorityIsCurrent(original, revision, integration.commandLinePrefixResetKeys)) {
                                            return@synchronized null
                                        }
                                        original
                                    } else {
                                        if (snapshot == null ||
                                            snapshot.commandText != commandLine ||
                                            snapshot.cursorOffset != cursorOffset
                                        ) {
                                            return@synchronized null
                                        }
                                        TerminalCommandEditContext(
                                            commandLine = snapshot,
                                            prefixResetKeys = integration.commandLinePrefixResetKeys,
                                            owner = editContextOwner,
                                            inputRevision = inputRevision,
                                            observationRevision = integration.commandLineObservationRevision,
                                            geometryRevision = geometryRevision,
                                            shellRevision = revision,
                                        )
                                    }
                                if (channel.pending != null) return@synchronized channel.join(expected, confirmationOnly)
                                if (!outboundWriter.isIdle()) {
                                    waitingForAdmission = true
                                    return@synchronized null
                                }
                                confirmedResult = channel.confirmedResult(expected, confirmationOnly)
                                if (confirmedResult != null) return@synchronized null
                                val pending = channel.begin(expected, confirmationOnly) ?: return@synchronized null
                                outboundWriter.submit(signal = false) { for (event in pending.input) inputEncoder.encodeEvent(event) }
                                pending
                            }
                        }
                    }
                } catch (failure: OutboundCapacityException) {
                    failWrite(failure)
                    null
                }
            if (query == null) {
                val previous = retiring
                if (previous != null) {
                    previous.await()
                    continue
                }
                if (waitingForAdmission) {
                    commandEditChanges.first {
                        synchronized(mutationLock) {
                            synchronized(outboundWriteLock) {
                                !isAcceptingInput() || (!processingOutput && outboundWriter.isIdle())
                            }
                        }
                    }
                    continue
                }
                return confirmedResult
            }
            outboundWriter.signalPending()
            return try {
                query.deferred.await()
            } finally {
                runtime.shellCompletion.release(query)
            }
        }
    }

    /**
     * Atomically validates [expected] and admits the complete semantic [events].
     * Checks session identity, cancellation, producer revision/snapshot and all
     * intervening editing input, producer authority, observation and resize under mutation, producer and admission
     * serialization. Rejection sends no prefix and does not consume capacity.
     * Partial output batches and pending native queries cannot admit edits. Once custom shell
     * completion code has run, that editor state needs a verified receipt even for a complete snapshot.
     * Success uses the same bounds, mode/policy capture and writer as [submitInput].
     *
     * The caller owns editor semantics: translate valid caret/deletion spans to
     * events before calling. A captured [TerminalCommandEditContext.prefixResetKeys]
     * sequence can clear the known prefix before inserting its replacement.
     * This method does not infer shell editing units from UTF-16 offsets.
     * Cancel obsolete requests through [TerminalCommandEditContext.cancel].
     * Cancellation/shutdown overlapping admission may win or lose; acceptance is
     * not transport completion or a remote execution acknowledgement.
     */
    public fun submitInput(
        expected: TerminalCommandEditContext,
        events: List<TerminalInputEvent>,
    ): TerminalInputAdmission =
        finishAdmission {
            synchronized(mutationLock) {
                val integration = runtime.shellIntegration
                integration?.withCommandLine { revision, snapshot ->
                    synchronized(outboundWriteLock) {
                        inputRejection() ?: when {
                            expected.isCancelled -> TerminalInputAdmission.CANCELLED
                            processingOutput ||
                                runtime.shellCompletion.pending != null ||
                                !commandEditAuthorityIsCurrent(expected, revision, integration.commandLinePrefixResetKeys) ||
                                !runtime.shellCompletion.permits(expected) &&
                                (
                                    expected.commandLine.requiresShellConfirmation ||
                                        runtime.shellCompletion.requiresConfirmation(expected) ||
                                        !commandObservationIsCurrent(expected, integration, snapshot)
                                ) ->
                                TerminalInputAdmission.STALE_CONTEXT
                            else -> {
                                enqueueCompoundInput(events)
                                if (events.isNotEmpty()) {
                                    expected.admittedInputRevision = inputRevision
                                    expected.admittedMetadataRevision = integration.state.revision.value
                                }
                                TerminalInputAdmission.ACCEPTED
                            }
                        }
                    }
                } ?: synchronized(outboundWriteLock) { inputRejection() ?: TerminalInputAdmission.UNSUPPORTED_CONTEXT }
            }
        }

    /**
     * Starts the connector with the session's current cell dimensions, preserving
     * text-area pixels and geometry accepted before startup. Geometry capture and
     * connector sizing share mutation serialization with viewport resizes.
     *
     * Startup, output ordering, and cleanup follow [start] with explicit dimensions.
     * Call off UI threads; startup can block and synchronously decode output.
     *
     * @throws IllegalStateException if startup was already attempted or closure has begun.
     */
    public fun start() {
        startWithGeometry {}
    }

    /**
     * Starts the connector after resizing core and transport to [columns] x
     * [rows]. This synchronous call permits one attempt. Concurrent or reentrant
     * attempts throw [IllegalStateException], as does starting a closed session.
     *
     * State remains [TerminalSessionState.Created] and input is ignored until
     * [TerminalConnector.start] returns successfully. Startup output is consumed
     * synchronously, but replies wait in the bounded outbound queue. If shutdown
     * has not begun, [TerminalSessionState.Running] then admits input and the
     * writer starts, preserving queued replies ahead of later input.
     *
     * Startup failure closes owned resources, retains the failure in [state],
     * and rethrows it with any cleanup failures suppressed.
     * Call off UI threads; synchronous startup output may decode images.
     *
     * @param columns initial terminal width; at least [TerminalBuffers.MIN_WIDTH].
     * @param rows initial terminal height count.
     * @throws IllegalArgumentException if either dimension is invalid.
     * @throws IllegalStateException if startup was already attempted or closure has begun.
     */
    public fun start(
        columns: Int,
        rows: Int,
    ) {
        require(columns >= TerminalBuffers.MIN_WIDTH) { "columns must be at least ${TerminalBuffers.MIN_WIDTH}, got $columns" }
        require(rows > 0) { "rows must be positive, got $rows" }
        startWithGeometry { terminal.resize(columns, rows) }
    }

    private fun startWithGeometry(updateGeometry: () -> Unit) {
        synchronized(connectorLifecycleLock) {
            check(!isSessionClosed() && !startAttempted) {
                "session already started or closed"
            }
            startAttempted = true

            try {
                if (isSessionClosed()) return
                mutate {
                    if (isSessionClosed()) return
                    val previousWidth = terminal.width
                    val previousHeight = terminal.height
                    updateGeometry()
                    if (terminal.width != previousWidth || terminal.height != previousHeight) {
                        advanceResizeSequence()
                    }
                    // Reading dimensions outside mutation could let a concurrent resize
                    // install newer geometry before startup reapplies a stale connector size.
                    resizeConnector(terminal.width, terminal.height)
                    if (!isSessionClosed()) completeResizeReporting()
                }
                if (!isSessionClosed()) connector.start(this)
                if (!isSessionClosed()) {
                    drainResponses()
                    mutableState.compareAndSet(TerminalSessionState.Created, TerminalSessionState.Running)
                }
            } catch (failure: Throwable) {
                transitionToClosed(TerminalSessionCloseEvent(exitCode = null, failure = failure, locallyRequested = false))
                throw failure
            }
        }
        outboundJob.start()
        try {
            submitStartupCommand()
        } catch (failure: OutboundCapacityException) {
            failWrite(failure)
        }
    }

    /**
     * Resizes core and the active connector, then requests a new published frame.
     *
     * @param columns target terminal column width; at least [TerminalBuffers.MIN_WIDTH].
     * @param rows target terminal row height.
     * @param oldScrollbackOffset The scrollback offset that was active in the UI before this resize.
     *   Pass 0 if the viewport was at the live screen (no scrollback).
     * @return A [Pair] of (newScrollbackOffset, newHistorySize) that the UI should apply to
     *   re-anchor the viewport to the same logical content after reflow.
     * @see resizeViewport for an atomic history baseline including discarded rows.
     */
    public fun resize(
        columns: Int,
        rows: Int,
        oldScrollbackOffset: Int = 0,
    ): Pair<Int, Int> {
        val result = resizeViewport(columns, rows, oldScrollbackOffset)
        return result.scrollbackOffset to result.historySize
    }

    /**
     * Resizes the terminal and connector and captures the viewport anchor and
     * history baseline under the same mutation lock. This keeps viewport resizes
     * ordered with application-requested column switches.
     *
     * Reflow may replace history storage and change its discarded-row counter.
     * Consumers that retain scrollback position must adopt the complete result
     * together, so later output is measured against the resized history.
     *
     * @param columns target terminal column width; at least [TerminalBuffers.MIN_WIDTH].
     * @param rows target terminal row height; must be positive.
     * @param oldScrollbackOffset pre-resize whole-row offset, or zero for live output.
     * @return the resized viewport and history metadata from one synchronized state.
     * @throws IllegalStateException if closure has begun. Invalid dimensions still fail validation first.
     */
    public fun resizeViewport(
        columns: Int,
        rows: Int,
        oldScrollbackOffset: Int = 0,
    ): TerminalViewportResizeResult = checkNotNull(tryResizeViewport(columns, rows, oldScrollbackOffset)) { "session is closed" }

    /**
     * Attempts the same terminal reflow as [resizeViewport].
     *
     * Returns null when closure wins admission. Terminal state and the connector then remain unchanged.
     * Presentation owners can continue to read retained frames.
     * Invalid dimensions fail validation first. Other failures propagate to the caller.
     * An admitted resize requests render publication even if a collaborator fails afterward.
     *
     * Calls serialize with terminal mutation. An admitted core resize can finish during closure.
     * Closure rejects later resize admissions. An admitted connector call can overlap disposal.
     * Call off UI threads: this synchronous method can wait for decoding or block in the connector.
     *
     * @param columns terminal column count; at least [TerminalBuffers.MIN_WIDTH].
     * @param rows positive terminal row count.
     * @param oldScrollbackOffset whole-row offset above the live screen, or zero.
     * @return the complete resize anchor, or null if closure has begun.
     */
    public fun tryResizeViewport(
        columns: Int,
        rows: Int,
        oldScrollbackOffset: Int = 0,
    ): TerminalViewportResizeResult? = tryResizeViewport(columns, rows, oldScrollbackOffset, 0, 0, pixelSizeSupplied = false)

    /**
     * Atomically resizes the grid and records its text-area pixel dimensions.
     *
     * [pixelWidth] and [pixelHeight] exclude host padding and chrome; zero in either
     * dimension marks both as unknown. Mode 2048 reports are admitted to the ordered
     * writer only after connector resize succeeds. Other admission, anchoring, and
     * failure rules are those of the cell-only [tryResizeViewport] overload.
     *
     * @param columns terminal column count; at least [TerminalBuffers.MIN_WIDTH].
     * @param rows positive terminal row count.
     * @param oldScrollbackOffset whole-row offset above the live screen, or zero.
     * @param pixelWidth nonnegative text-area width in pixels.
     * @param pixelHeight nonnegative text-area height in pixels.
     * @return the complete resize anchor, or null if closure has begun.
     */
    public fun tryResizeViewport(
        columns: Int,
        rows: Int,
        oldScrollbackOffset: Int,
        pixelWidth: Int,
        pixelHeight: Int,
    ): TerminalViewportResizeResult? =
        tryResizeViewport(columns, rows, oldScrollbackOffset, pixelWidth, pixelHeight, pixelSizeSupplied = true)

    private fun tryResizeViewport(
        columns: Int,
        rows: Int,
        oldScrollbackOffset: Int,
        pixelWidth: Int,
        pixelHeight: Int,
        pixelSizeSupplied: Boolean,
    ): TerminalViewportResizeResult? {
        require(columns >= TerminalBuffers.MIN_WIDTH) { "columns must be at least ${TerminalBuffers.MIN_WIDTH}, got $columns" }
        require(rows > 0) { "rows must be positive, got $rows" }
        require(pixelWidth >= 0 && pixelHeight >= 0) { "pixel dimensions must be nonnegative" }
        if (isSessionClosed()) return null

        try {
            return mutate {
                if (isSessionClosed()) return null
                drainResponses()
                geometryRevision++
                var resizeCompleted = false
                var coreResizeCompleted = false
                try {
                    val previousWidth = terminal.width
                    val previousHeight = terminal.height
                    val anchor =
                        if (!pixelSizeSupplied) {
                            terminal.resize(columns, rows, oldScrollbackOffset)
                        } else {
                            terminal.resize(columns, rows, oldScrollbackOffset, pixelWidth, pixelHeight)
                        }
                    val (scrollbackOffset, historySize) = anchor
                    coreResizeCompleted = true
                    // Advance the session-local sequence only for an applied grid change.
                    // A later connector failure does not roll back or advance it further.
                    if (terminal.width != previousWidth || terminal.height != previousHeight) {
                        advanceResizeSequence()
                    }
                    runtime.shellIntegration?.outputProcessed()
                    var resizedViewport: TerminalViewportResizeResult? = null
                    renderReader.readRenderFrame { frame ->
                        resizedViewport = TerminalViewportResizeResult(scrollbackOffset, historySize, frame.discardedCount)
                    }
                    resizeConnector(columns, rows)
                    val result = checkNotNull(resizedViewport) { "Render reader did not expose the resized terminal frame" }
                    resizeCompleted = true
                    completeResizeReporting()
                    result
                } finally {
                    if (!resizeCompleted) {
                        val reportQueued = terminal.pendingResponseBytes != 0
                        if (coreResizeCompleted || reportQueued) resizePending = true
                        resizeReportPending = resizeReportPending || reportQueued
                        // Regenerate current geometry on completion, rather than retaining
                        // stale bytes or bypassing later mode and permission changes.
                        terminal.clearResponseBytes()
                    }
                }
            }
        } catch (failure: OutboundCapacityException) {
            failWrite(failure)
            throw failure
        } finally {
            invalidateRender()
        }
    }

    private fun advanceResizeSequence() {
        resizeSequence = if (resizeSequence == Long.MAX_VALUE) 1L else resizeSequence + 1L
    }

    private fun resizeConnector(
        columns: Int,
        rows: Int,
    ) {
        if (!isSessionClosed()) connector.resize(columns, rows)
    }

    private fun completeResizeReporting() {
        if (resizeReportPending && terminal.pendingResponseBytes == 0) {
            terminal.requestWindowReport(TerminalResponseChannel.WINDOW_REPORT_IN_BAND_SIZE)
        }
        resizePending = false
        resizeReportPending = false
        drainResponses()
    }

    /**
     * Updates text-area pixels only if the open session still has the expected grid.
     *
     * Grid validation and metadata mutation share session serialization. Returns false
     * without mutation when closure has begun, the grid differs, or a previous resize
     * has not completed; callers can then use [tryResizeViewport] for a full resize.
     * A successful update preserves content, selection anchors, and render generations.
     * Subscribed notifications enter the ordered writer before this call returns.
     *
     * @param columns expected terminal column count; at least [TerminalBuffers.MIN_WIDTH].
     * @param rows expected positive terminal row count.
     * @param pixelWidth nonnegative text-area width excluding padding; zero means unknown.
     * @param pixelHeight nonnegative text-area height excluding padding; zero means unknown.
     * @return true if pixel metadata was admitted for the matching grid.
     */
    public fun tryUpdateViewportPixels(
        columns: Int,
        rows: Int,
        pixelWidth: Int,
        pixelHeight: Int,
    ): Boolean {
        require(columns >= TerminalBuffers.MIN_WIDTH) { "columns must be at least ${TerminalBuffers.MIN_WIDTH}, got $columns" }
        require(rows > 0) { "rows must be positive, got $rows" }
        require(pixelWidth >= 0 && pixelHeight >= 0) { "pixel dimensions must be nonnegative" }
        if (isSessionClosed()) return false
        try {
            return mutate {
                if (isSessionClosed() || resizePending || terminal.width != columns || terminal.height != rows) return false
                geometryRevision++
                terminal.setWindowSizePixels(pixelWidth, pixelHeight)
                drainResponses()
                true
            }
        } catch (failure: OutboundCapacityException) {
            failWrite(failure)
            throw failure
        }
    }

    /**
     * Applies the host's East Asian Ambiguous width policy for future writes.
     *
     * Existing stored content keeps its current cell shape; changing this
     * setting does not reinterpret already-written rows.
     *
     * @param enabled whether ambiguous codepoints occupy two cells.
     */
    public fun setTreatAmbiguousAsWide(enabled: Boolean) {
        mutate {
            if (isSessionClosed()) return
            terminal.setTreatAmbiguousAsWide(enabled)
        }
    }

    /**
     * Sets the theme-configured color palette for the session.
     *
     * This method propagates the theme changes down to the core under the
     * mutation lock.
     *
     * @param palette the theme color palette configuration.
     */
    public fun setThemePalette(palette: TerminalColorPalette) {
        var failedDrain: OutboundCapacityException? = null
        try {
            mutate {
                if (isSessionClosed()) return
                val adapter = hostCommandAdapter
                try {
                    if (adapter != null) adapter.setThemePalette(palette) else terminal.setThemePalette(palette)
                } catch (failure: Throwable) {
                    // Palette state is already committed when a host observer fails.
                    // Preserve its report's order and the initiating callback failure.
                    try {
                        drainResponses()
                    } catch (drainFailure: Throwable) {
                        if (drainFailure is OutboundCapacityException) failedDrain = drainFailure
                        failure.addSuppressed(drainFailure)
                    }
                    throw failure
                }
                drainResponses()
            }
        } catch (failure: OutboundCapacityException) {
            failWrite(failure)
            throw failure
        } finally {
            failedDrain?.let { failWrite(it) }
            invalidateRender()
        }
    }

    /**
     * Updates the current and default cursor shape for the session.
     *
     * @param shape host-configured cursor shape, also used by later cursor resets.
     */
    public fun setCursorShape(shape: TerminalRenderCursorShape) {
        mutate {
            if (isSessionClosed()) return
            terminal.setDefaultCursorShape(shape)
            terminal.setCursorShape(shape)
        }
        invalidateRender()
    }

    /**
     * Nonblocking snapshot of whether this session permits host notifications.
     *
     * Safe to read from any thread. Returns false once closure starts or when a
     * caller-owned parser has no session-managed host adapter. This snapshot does
     * not reserve permission: deferred notification delivery must recheck it.
     */
    public val hostNotificationsAllowed: Boolean
        get() = !isClosed && hostCommandAdapter?.currentPolicy?.notificationPolicy == HostControlPolicy.ALLOW

    /**
     * Updates the active host security policy dynamically.
     * Denying progress clears retained progress and program status before this
     * call returns. Closed sessions ignore updates.
     *
     * @param policy new security policy.
     */
    public fun setHostPolicy(policy: HostPolicy) {
        mutate {
            synchronized(outboundWriteLock) {
                if (isSessionClosed()) return
                hostCommandAdapter?.setHostPolicy(policy)
                if (policy.progressPolicy == HostControlPolicy.DENY) {
                    progressTracker.clear()
                    runtime.programStatus.clear()
                }
                if (mutableState.value == TerminalSessionState.Created && policy.terminalResponsePolicy == HostControlPolicy.DENY) {
                    terminal.clearResponseBytes()
                }
                clipboardReads?.policyChanged()
                kittyClipboard?.policyChanged()
            }
        }
    }

    /**
     * Updates the active terminal input policy dynamically.
     *
     * Serializes with outbound encoding and publishes the Backarrow default for
     * mode queries. This monitor protects encoding and admission only; a blocked
     * connector never holds it.
     * Encoder rejection propagates without changing the session policy or mode-report default.
     *
     * @param policy new input policy.
     */
    override fun setInputPolicy(policy: TerminalInputPolicy) {
        synchronized(outboundWriteLock) {
            if (isSessionClosed()) return
            inputEncoder.setInputPolicy(policy)
            inputPolicy = policy
            hostCommandAdapter?.setDefaultBackarrowSendsBackspace(
                policy.backspacePolicy == BackspacePolicy.BACKSPACE,
            )
        }
    }

    /**
     * Updates only the active paste control-character policy.
     *
     * Other host-bound input behavior, including PTY-specific Return handling,
     * is preserved. The update is serialized with input encoding because the
     * default encoder owns reusable scratch buffers.
     *
     * @param policy new control-character policy; bracketed-paste protection remains enabled.
     */
    public fun setPasteControlPolicy(policy: PasteControlPolicy) {
        synchronized(outboundWriteLock) {
            if (isSessionClosed()) return
            val next = inputPolicy.copy(pasteControlPolicy = policy)
            inputEncoder.setInputPolicy(next)
            inputPolicy = next
        }
    }

    private fun inputRejection(): TerminalInputAdmission? =
        when {
            isSessionClosed() -> TerminalInputAdmission.CLOSED
            state.value !== TerminalSessionState.Running -> TerminalInputAdmission.NOT_RUNNING
            else -> null
        }

    private inline fun admitInput(block: () -> Unit): TerminalInputAdmission =
        finishAdmission {
            synchronized(outboundWriteLock) {
                inputRejection() ?: run {
                    block()
                    TerminalInputAdmission.ACCEPTED
                }
            }
        }

    private inline fun finishAdmission(block: () -> TerminalInputAdmission): TerminalInputAdmission {
        try {
            val result = block()
            if (result == TerminalInputAdmission.ACCEPTED) {
                inputAdmissions.tryEmit(Unit)
                outboundWriter.signalPending()
            }
            return result
        } catch (failure: OutboundCapacityException) {
            failWrite(failure)
            return TerminalInputAdmission.CAPACITY_EXCEEDED
        }
    }

    /**
     * Copies exactly [length] bytes starting at [offset] into the ordered writer.
     * The caller must keep the range stable until return and may then reuse it.
     * Bytes are neither decoded nor sanitized, encoded, or framed as paste.
     * Use [submitInput] for keyboard, mouse, IME, or paste semantics.
     *
     * Concurrent producers are serialized at admission with keys, bulk input,
     * startup commands and parser replies. Empty ranges succeed only while
     * running and do not cancel startup. The byte queue is bounded to 8 MiB;
     * exceeding its remaining capacity fails the session without admitting any
     * of this range. Admission is not write completion: close discards pending
     * work and may interrupt an active write. Resize is synchronous and has no
     * position in this byte queue; it is not a flush or write barrier.
     *
     * @throws IllegalArgumentException for invalid slices, even before start or
     * after close. Validation is overflow-safe and does not change the session.
     */
    @JvmOverloads
    public fun submitBytes(
        bytes: ByteArray,
        offset: Int = 0,
        length: Int = bytes.size - offset,
    ): TerminalInputAdmission {
        bytes.checkBounds(offset, length)
        return admitInput {
            outboundWriter.submit(signal = false) { outboundWriter.append(bytes, offset, length) }
            if (length != 0) {
                inputRevision++
                startupSubmission?.cancel(TerminalStartupCommandStatus.CANCELLED_BY_INPUT)
            }
        }
    }

    /**
     * Handles an explicit user Paste gesture with the negotiated Kitty MIME clipboard mode.
     * Use only for a trusted UI action. If this returns false, use the normal text paste path.
     * A true result claims the gesture while the offered formats and any reply are resolved
     * asynchronously. A host must enable the mode capability and provide MIME paste snapshots.
     *
     * @param primary true for the platform primary selection, false for the ordinary clipboard.
     */
    public fun requestClipboardPaste(primary: Boolean = false): Boolean = requestClipboardPaste(primary, owner = null)

    /**
     * Creates a lifetime for Paste actions from one host binding. Close it when the
     * binding ends to retire its clipboard captures, grants, and uncommitted replies.
     */
    public fun createClipboardPasteScope(): ClipboardPasteScope = ClipboardPasteScope(this)

    /** Immutable glyph glossary from the latest successful frame publication. */
    public val registeredGlyphs: StateFlow<TerminalRenderGlyphs> get() = glyphProtocol.state

    /**
     * Enables protocol negotiation while a renderer is bound to this session.
     * Close the handle on unbind. The optional font coverage callback runs in parser order and
     * must be thread-safe and return immediately from a prepared cache, or return null if unknown.
     * When several renderers are attached, the first available answer is used.
     */
    public fun attachGlyphRenderer(fontCoverage: ((Int) -> Boolean?)? = null): AutoCloseable = glyphProtocol.attach(fontCoverage)

    /** Revokes pending or offered paste access after a host revokes clipboard consent. */
    public fun revokeClipboardPasteAuthorization() {
        kittyClipboard?.discardPasteAuthorization()
    }

    /** Paste actions owned by one host binding. Closing this scope leaves the session open. */
    public class ClipboardPasteScope internal constructor(
        private val session: TerminalSession,
    ) : AutoCloseable {
        internal var closed: Boolean = false
            private set

        /** Claims a trusted Paste action when the session enables Kitty paste events. */
        public fun requestPaste(primary: Boolean = false): Boolean = session.requestClipboardPaste(primary, this)

        /** Retires this binding's pending clipboard access and expires its outstanding grant. */
        override fun close() {
            synchronized(session.outboundWriteLock) {
                if (closed) return
                closed = true
                session.kittyClipboard?.discardPasteAuthorization(this)
            }
        }
    }

    private fun requestClipboardPaste(
        primary: Boolean,
        owner: ClipboardPasteScope?,
    ): Boolean =
        admitInput {
            if (owner?.closed == true ||
                !TerminalModeBits.hasFlag(terminal.getModeBitsSnapshot(), TerminalModeBits.KITTY_PASTE_EVENTS)
            ) {
                return false
            }
            val clipboard = kittyClipboard ?: return false
            clipboard.offerPaste(primary, owner)
            startupSubmission?.cancel(TerminalStartupCommandStatus.CANCELLED_BY_INPUT)
            inputRevision++
        } == TerminalInputAdmission.ACCEPTED

    /**
     * Admits one immutable semantic event with explicit lifecycle/capacity feedback.
     * Keys, focus and mouse encode synchronously into the byte queue. Paste and
     * replacement retain source text and admission-time modes/policy for the
     * background encoder within the shared bulk budget (16 operations and
     * 16,777,216 UTF-16/deletion units, including active work).
     *
     * Mode/policy suppression and empty input still return ACCEPTED while running;
     * that result promises admission, not emitted bytes or transport completion.
     * Encoder argument failures propagate with staged bytes rolled back. Background
     * encoding/transport failures close the session through [state] and [failure].
     * Existing [TerminalInputEncoder] methods use this path and discard the result.
     * Mouse coordinates and replacement counts retain their event conventions.
     */
    public fun submitInput(event: TerminalInputEvent): TerminalInputAdmission =
        when (event) {
            is TerminalPasteEvent, is TerminalTextReplacementEvent ->
                admitInput {
                    val workUnits = event.workUnits()
                    enqueueTextInput(workUnits, event.cancelsStartup()) { encodeEvent(event) }
                    if (workUnits != 0L) inputRevision++
                }
            else ->
                admitInput {
                    val byteCount = outboundWriter.submit(signal = false) { inputEncoder.encodeEvent(event) }
                    if (byteCount != 0 && event.affectsCommandEdit()) inputRevision++
                    if (event.cancelsStartup()) startupSubmission?.cancel(TerminalStartupCommandStatus.CANCELLED_BY_INPUT)
                }
        }

    /**
     * Admits a phase of a held key from a physical keyboard source.
     *
     * Use the same [source] object and key identity for every phase. Printable
     * strokes whose character can change during the hold supply a stable
     * [TerminalKeyEvent.unshiftedCodepoint]. A release uses the mode of the press
     * it closes. A repeat after a keyboard protocol change closes the earlier
     * press and begins a new one in the current mode.
     *
     * Use [releaseTrackedKeys] when canceling the source's held keys.
     * Use [submitInput] for standalone keys and committed text.
     *
     * @param source identity of the input source, compared by reference.
     * @param event observed press, repeat, or release, or a release on cancellation.
     * @return the session's input admission outcome.
     */
    public fun submitTrackedKey(
        source: Any,
        event: TerminalKeyEvent,
    ): TerminalInputAdmission {
        require(event.codepoint != TerminalKeyEvent.TEXT_ONLY_CODEPOINT) { "Tracked input requires a key identity" }
        return admitInput {
            val modes = terminal.getKeyboardModeSnapshot()
            val byteCount =
                outboundWriter.submit(signal = false) {
                    trackedKeyboardInput.submit(source, event, modes)
                }
            if (byteCount != 0 && event.affectsCommandEdit()) inputRevision++
            if (event.cancelsStartup()) startupSubmission?.cancel(TerminalStartupCommandStatus.CANCELLED_BY_INPUT)
        }
    }

    /**
     * Releases a keyboard source's held keys in reverse press order.
     *
     * Use this on focus loss or before detaching a keyboard source. Releases
     * are admitted in one outbound operation. Repeated calls are safe.
     *
     * @param source identity previously supplied to [submitTrackedKey].
     * @return the session's input admission outcome.
     */
    public fun releaseTrackedKeys(source: Any): TerminalInputAdmission =
        admitInput {
            outboundWriter.submit(signal = false) {
                trackedKeyboardInput.cancel(source)
            }
        }

    /**
     * Admits [events] as one indivisible outbound operation, copying the list before
     * return. Keep the list stable during the call; event values are immutable.
     * All events use one admission-time mode/policy snapshot on the background
     * encoder. Later keys, bytes and replies cannot interleave even when this
     * operation spans native writes. Closure/failure may still interrupt its prefix.
     *
     * At most 256 events fit in one compound operation. It shares the bulk budget
     * with paste/replacement, counting each event's retained text and deletion
     * work with a minimum of one unit. Over-budget batches fail closed before any event is
     * admitted. An empty batch is an accepted no-op only while running.
     *
     * This overload guarantees byte ordering only. Use a captured command-edit
     * context with the conditional overload to validate a shell revision.
     * Observe [state] to cancel response-dependent work on termination.
     */
    public fun submitInput(events: List<TerminalInputEvent>): TerminalInputAdmission = admitInput { enqueueCompoundInput(events) }

    private fun enqueueCompoundInput(events: List<TerminalInputEvent>) {
        if (events.size > MAX_COMPOUND_INPUT_EVENTS) throw OutboundCapacityException("Terminal input exceeds 256 events")
        if (events.isNotEmpty()) {
            val owned = events.toTypedArray()
            var workUnits = 0L
            var cancelStartup = false
            var affectsCommandEdit = false
            for (event in owned) {
                workUnits += maxOf(1L, event.workUnits())
                cancelStartup = cancelStartup || event.cancelsStartup()
                affectsCommandEdit = affectsCommandEdit || event.affectsCommandEdit()
            }
            enqueueTextInput(workUnits, cancelStartup) {
                for (event in owned) encodeEvent(event)
            }
            if (affectsCommandEdit) inputRevision++
        }
    }

    private fun TerminalInputEvent.affectsCommandEdit(): Boolean = this !is TerminalKeyEvent || type != TerminalKeyEventType.RELEASE

    private fun TerminalInputEvent.workUnits(): Long =
        when (this) {
            is TerminalKeyEvent -> associatedText?.length?.toLong() ?: 0L
            is TerminalPasteEvent -> text.length.toLong()
            is TerminalTextReplacementEvent -> replacementText.length.toLong() + deleteAfterCursorCount + deleteBeforeCursorCount
            is TerminalFocusEvent, is TerminalMouseEvent -> 0L
        }

    private fun TerminalInputEvent.cancelsStartup(): Boolean =
        when (this) {
            is TerminalKeyEvent -> type != TerminalKeyEventType.RELEASE
            is TerminalPasteEvent -> text.isNotEmpty()
            is TerminalTextReplacementEvent -> true
            is TerminalFocusEvent, is TerminalMouseEvent -> false
        }

    private fun TerminalInputEncoder.encodeEvent(event: TerminalInputEvent) {
        when (event) {
            is TerminalKeyEvent -> encodeKey(event)
            is TerminalPasteEvent -> encodePaste(event)
            is TerminalTextReplacementEvent -> encodeTextReplacement(event)
            is TerminalFocusEvent -> encodeFocus(event)
            is TerminalMouseEvent -> encodeMouse(event)
        }
    }

    private inline fun enqueueTextInput(
        workUnits: Long,
        cancelStartup: Boolean,
        crossinline encode: TerminalInputEncoder.() -> Unit,
    ) {
        if (workUnits != 0L) {
            val modes = terminal.getKeyboardModeSnapshot()
            val policy = inputPolicy
            outboundWriter.submitBulk(workUnits, signal = false) {
                bulkInputModes = modes
                bulkInputEncoder.setInputPolicy(policy)
                bulkInputEncoder.encode()
            }
        }
        if (cancelStartup) startupSubmission?.cancel(TerminalStartupCommandStatus.CANCELLED_BY_INPUT)
    }

    /**
     * Clears the active screen and its history without sending input to the connector.
     *
     * Call off UI threads and outside a frame lease or output callback.
     * Mutation admission orders this operation with output and resize, including active decoding.
     * Admission succeeds before start and while running. Closure returns false without changing retained output.
     * An operation admitted before closure can finish.
     *
     * The cursor position, modes, pen, margins, tab stops, saved cursor, and inactive buffer remain unchanged.
     * Pending wrap is cancelled. Blank cells use the current erase attributes.
     * New line identities invalidate old anchors. Applied frames invalidate selection and refresh search.
     * The selected shell producer receives [TerminalShellIntegration.bufferCleared] under mutation serialization.
     * Host-owned metadata remains host-owned; its old line identities no longer resolve.
     *
     * This operation has no position in the outbound queue and does not wait for pending writes.
     * Parser state remains intact, including incomplete escape sequences and UTF-8 input.
     * Collaborator failures propagate after any completed mutation; render invalidation still runs.
     *
     * @return true when clearing was admitted, or false when closure has begun.
     * @throws IllegalStateException on reentry from an output or clear callback.
     */
    public fun clearBuffer(): Boolean {
        var completedShellQuery: TerminalShellCompletionChannel.Pending? = null
        try {
            mutate {
                if (isSessionClosed()) return false
                check(!processingOutput) { "Output callbacks must not reenter the session" }
                geometryRevision++
                processingOutput = true
                try {
                    terminal.eraseBuffer()
                    var buffer: TerminalRenderBufferKind? = null
                    renderReader.readRenderFrame { frame -> buffer = frame.activeBuffer }
                    runtime.shellIntegration?.bufferCleared(
                        checkNotNull(buffer) { "Render reader did not expose the cleared terminal frame" },
                    )
                } finally {
                    processingOutput = false
                    completedShellQuery = finishShellCompletion()
                }
            }
            return true
        } finally {
            completedShellQuery?.complete()
            invalidateRender()
        }
    }

    override fun encodeKey(event: TerminalKeyEvent) {
        submitInput(event)
    }

    override fun encodePaste(event: TerminalPasteEvent) {
        submitInput(event)
    }

    override fun encodeTextReplacement(event: TerminalTextReplacementEvent) {
        submitInput(event)
    }

    override fun encodeFocus(event: TerminalFocusEvent) {
        submitInput(event)
    }

    override fun encodeMouse(event: TerminalMouseEvent) {
        submitInput(event)
    }

    /**
     * Consumes host bytes synchronously, mutating parser/core before returning.
     * Output callbacks must not reenter this operation.
     * Parser or callback failures stop the input call and propagate unchanged.
     * The connector must stop delivery and report the failure through [onError].
     */
    override fun onBytes(
        bytes: ByteArray,
        offset: Int,
        length: Int,
    ) {
        bytes.checkBounds(offset, length)
        if (isSessionClosed()) return

        var completedShellQuery: TerminalShellCompletionChannel.Pending? = null
        try {
            checkAdmissionReentry()
            synchronized(mutationAdmission) {
                if (isSessionClosed()) return
                check(!processingOutput) { "Output callbacks must not reenter the session" }
                val yielding = graphicsParser
                var consumed = 0
                var finished = false
                synchronized(mutationLock) {
                    if (isSessionClosed()) return
                    processingOutput = true
                    try {
                        if (yielding == null) {
                            parser.accept(bytes, offset, length)
                            finished = true
                        } else {
                            consumed = yielding.acceptUntilGraphics(bytes, offset, length)
                            drainResponses()
                            finished = !yielding.hasPendingGraphics && consumed >= length
                        }
                        if (finished && !isSessionClosed()) {
                            runtime.shellIntegration?.outputProcessed()
                            drainResponses()
                        }
                    } finally {
                        if (finished || isSessionClosed()) {
                            processingOutput = false
                            completedShellQuery = finishShellCompletion()
                            finished = true
                        }
                    }
                }
                if (!finished && yielding != null) {
                    try {
                        while (true) {
                            if (yielding.hasPendingGraphics) {
                                yielding.consumePendingGraphics { command, data, used ->
                                    if (isSessionClosed()) return@consumePendingGraphics
                                    val decoded = graphicsDecoder.decode(command, data, used)
                                    synchronized(mutationLock) {
                                        if (!isSessionClosed()) {
                                            checkNotNull(
                                                hostCommandAdapter,
                                            ).applyDecodedGraphicsCommand(command, decoded.image, decoded.status)
                                            drainResponses()
                                        }
                                    }
                                }
                            }
                            var done = false
                            synchronized(mutationLock) {
                                if (isSessionClosed()) {
                                    done = true
                                } else if (consumed < length) {
                                    consumed += yielding.acceptUntilGraphics(bytes, offset + consumed, length - consumed)
                                    drainResponses()
                                    done = !yielding.hasPendingGraphics && consumed >= length
                                } else {
                                    done = !yielding.hasPendingGraphics
                                }
                                if (done && !isSessionClosed()) {
                                    runtime.shellIntegration?.outputProcessed()
                                    drainResponses()
                                    processingOutput = false
                                    completedShellQuery = finishShellCompletion()
                                }
                            }
                            if (done) break
                        }
                    } finally {
                        synchronized(mutationLock) {
                            if (processingOutput) {
                                processingOutput = false
                                completedShellQuery = finishShellCompletion()
                            }
                        }
                    }
                }
                submitStartupCommand()
            }
        } catch (failure: OutboundCapacityException) {
            failWrite(failure)
        } finally {
            completedShellQuery?.complete()
        }
        invalidateRender(immediate = false)
    }

    // Called under mutation serialization after the complete output or local-clear operation.
    private fun finishShellCompletion(): TerminalShellCompletionChannel.Pending? {
        if (runtime.shellCompletion.pending?.responded != true) return null
        val integration = runtime.shellIntegration ?: return null
        return integration.withCommandLine { revision, _ ->
            synchronized(outboundWriteLock) {
                runtime.shellCompletion.finish(inputRevision, geometryRevision, revision, integration.commandLinePrefixResetKeys)
            }
        }
    }

    private fun submitStartupCommand() {
        val submission = startupSubmission
        if (submission?.status?.value == TerminalStartupCommandStatus.WAITING) {
            synchronized(mutationLock) {
                if (processingOutput || runtime.shellIntegration?.promptReady?.value != true) return
                outboundWriter.submit {
                    if (isAcceptingInput()) {
                        renderReader.readRenderFrame { frame ->
                            if (frame.activeBuffer == TerminalRenderBufferKind.PRIMARY) {
                                submission.submit(inputEncoder)
                                if (submission.status.value == TerminalStartupCommandStatus.SUBMITTED) inputRevision++
                            }
                        }
                    }
                }
            }
        }
    }

    /**
     * Invalidates the current requested viewport without changing its offset or
     * row count.
     */
    private fun invalidateRender(immediate: Boolean = true) {
        if (isSessionClosed()) return
        pendingRenderGeneration.incrementAndGet()
        renderRequests.trySend(Unit)
        if (immediate) immediateRenderRequests.trySend(Unit)
    }

    /**
     * Requests a render-cache publication for a caller-owned scrollback viewport.
     *
     * The offset is transient render request state, not terminal state. UI
     * layers own scrollback policy and pass the desired offset for each
     * publication they need. A newer request replaces the active render
     * viewport for this session.
     *
     * @param scrollbackOffset logical whole-row offset from live viewport.
     */
    public fun requestRender(scrollbackOffset: Int) {
        requestRender(scrollbackOffset, viewportRows = 0)
    }

    /**
     * Requests a render-cache publication with optional render-only viewport
     * overscan rows.
     *
     * [viewportRows] greater than zero asks the render reader to expose that
     * many rows when possible. This is UI composition state and must not resize
     * the terminal or connector.
     *
     * @param scrollbackOffset logical whole-row offset from live viewport.
     * @param viewportRows row count requested from the render cache.
     */
    public fun requestRender(
        scrollbackOffset: Int,
        viewportRows: Int,
    ) {
        if (isSessionClosed()) return
        pendingRenderRequest.set(
            packRenderRequest(
                scrollbackOffset = scrollbackOffset.coerceAtLeast(0),
                viewportRows = viewportRows.coerceAtLeast(0),
            ),
        )
        invalidateRender()
    }

    private fun scheduleSynchronizedOutputTimeout() {
        if (synchronizedTimeoutJob.get() != null || isSessionClosed()) return

        val timeoutJob =
            sessionScope.launch(start = CoroutineStart.LAZY) {
                try {
                    delay(SYNCHRONIZED_OUTPUT_TIMEOUT_MS.milliseconds)
                    var changed = false
                    mutate {
                        if (isSessionClosed()) return@mutate
                        if (terminal.getModeSnapshot().isSynchronizedOutput) {
                            terminal.setSynchronizedOutput(false)
                            changed = true
                        }
                    }
                    if (changed) invalidateRender()
                } finally {
                    synchronizedTimeoutJob.compareAndSet(currentCoroutineContext().job, null)
                }
            }

        if (synchronizedTimeoutJob.compareAndSet(null, timeoutJob)) {
            timeoutJob.start()
        } else {
            timeoutJob.cancel(CancellationException("Synchronized output timeout superseded"))
        }
    }

    private fun cancelSynchronizedOutputTimeout() {
        synchronizedTimeoutJob
            .getAndSet(null)
            ?.cancel(CancellationException("Synchronized output timeout cancelled"))
    }

    private suspend fun drainRenderRequests() {
        var publishedGeneration = mutableRenderGeneration.value
        val failedGeneration = NO_RENDER_GENERATION
        while (!isSessionClosed()) {
            currentCoroutineContext().ensureActive()
            immediateRenderRequests.tryReceive()
            val generation = pendingRenderGeneration.get()
            if (generation == publishedGeneration || generation == failedGeneration) return

            val request = pendingRenderRequest.get()
            val offset = unpackScrollbackOffset(request)
            val rows = unpackViewportRows(request)

            val context = currentCoroutineContext()
            try {
                synchronized(mutationLock) {
                    if (isSessionClosed()) return
                    if (terminal.getModeSnapshot().isSynchronizedOutput) {
                        scheduleSynchronizedOutputTimeout()
                        return
                    }
                    cancelSynchronizedOutputTimeout()
                    publishRenderFrame(offset, rows)
                    publishedGeneration = generation
                    context.ensureActive()
                    mutableRenderGeneration.value = generation
                }
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                return
            }

            // The first publication after an idle period is immediate. While
            // host output remains active, wait one display interval before
            // sampling the packed request and generation again. Explicit UI
            // requests interrupt the wait so scrolling and resizing stay
            // responsive. The last host invalidation becomes a trailing frame.
            withTimeoutOrNull(RENDER_PUBLICATION_INTERVAL_MS.milliseconds) {
                immediateRenderRequests.receiveCatching()
            }
        }
    }

    private fun publishRenderFrame(
        scrollbackOffset: Int,
        viewportRows: Int,
    ) {
        val glyphs = glyphProtocol.snapshotForPublication()
        runtime.publisher.updateAndPublish(this, scrollbackOffset, viewportRows, glyphs)
        glyphProtocol.onPublished(glyphs)
    }

    /**
     * Reads a short-lived render frame while holding the terminal mutation lock.
     *
     * UI callers should use this session-level reader rather than reading the
     * core buffer directly, so parser output and resize cannot mutate the grid
     * while a renderer copies primitive row data.
     * Frames and their backing arrays are borrowed for the callback only.
     * The callback must not block on UI work, close the session, or reenter mutation.
     *
     * @param consumer the frame consumer to invoke.
     */
    override fun readRenderFrame(consumer: TerminalRenderFrameConsumer) {
        readRenderFrame(scrollbackOffset = 0, consumer = consumer)
    }

    /**
     * Reads a render frame with a specified scrollback offset.
     *
     * @param scrollbackOffset whole-row offset from the live viewport.
     * @param consumer the frame consumer to invoke.
     */
    override fun readRenderFrame(
        scrollbackOffset: Int,
        consumer: TerminalRenderFrameConsumer,
    ) {
        synchronized(mutationLock) {
            val sequence = resizeSequence
            renderReader.readRenderFrame(
                scrollbackOffset,
                TerminalRenderFrameConsumer { frame ->
                    consumer.accept(SessionRenderFrame(frame, sequence))
                },
            )
        }
    }

    /**
     * Reads a render frame with a specified scrollback offset and viewport rows limit.
     *
     * @param scrollbackOffset whole-row offset from the live viewport.
     * @param viewportRows row count requested.
     * @param consumer the frame consumer to invoke.
     */
    override fun readRenderFrame(
        scrollbackOffset: Int,
        viewportRows: Int,
        consumer: TerminalRenderFrameConsumer,
    ) {
        synchronized(mutationLock) {
            val sequence = resizeSequence
            renderReader.readRenderFrame(
                scrollbackOffset,
                viewportRows,
                TerminalRenderFrameConsumer { frame ->
                    consumer.accept(SessionRenderFrame(frame, sequence))
                },
            )
        }
    }

    /**
     * Reads an absolute terminal row range while holding the mutation lock.
     *
     * Resolving absolute rows and copying their frame are one atomic operation,
     * so incoming output cannot shift a selection onto unrelated scrollback
     * rows between coordinate conversion and frame access.
     *
     * @param startAbsoluteRow inclusive first requested absolute row.
     * @param endAbsoluteRow inclusive last requested absolute row.
     * @param consumer the frame consumer to invoke.
     */
    override fun readRenderFrameForAbsoluteRange(
        startAbsoluteRow: Long,
        endAbsoluteRow: Long,
        consumer: TerminalRenderFrameConsumer,
    ) {
        synchronized(mutationLock) {
            val sequence = resizeSequence
            renderReader.readRenderFrameForAbsoluteRange(
                startAbsoluteRow,
                endAbsoluteRow,
                TerminalRenderFrameConsumer { frame ->
                    consumer.accept(SessionRenderFrame(frame, sequence))
                },
            )
        }
    }

    /**
     * Records remote closure, releases the connector, and finalizes parser/render
     * state exactly once. The connector must deliver its final bytes first.
     */
    override fun onClosed(exitCode: Int?) {
        transitionToClosed(TerminalSessionCloseEvent(exitCode = exitCode, failure = null, locallyRequested = false))
    }

    /**
     * Records transport failure and treats it as remote closure without a
     * process exit code.
     *
     * @param error the transport failure exception.
     */
    override fun onError(error: Throwable) {
        transitionToClosed(TerminalSessionCloseEvent(exitCode = null, failure = error, locallyRequested = false))
    }

    /**
     * Stops accepting input, releases the connector, flushes parser EOF, and
     * synchronously publishes the last requested viewport, including synchronized
     * output. Publication waits for active frame-copy callbacks and available
     * render buffers; do not call from a render-reader or leased-cache callback.
     *
     * The first termination owns cleanup and its event is retained. Concurrent or
     * reentrant calls return without waiting; observe [state] for completed cleanup.
     * Every cleanup is attempted. Local cleanup failures are rethrown with later
     * failures suppressed; failure-triggered cleanup adds them to the original cause.
     */
    override fun close() {
        transitionToClosed(
            event = TerminalSessionCloseEvent(exitCode = null, failure = null, locallyRequested = true),
        )
    }

    /**
     * Claims local shutdown immediately and performs cleanup on the cleanup dispatcher.
     * Suitable for UI disposal: it never waits for graphics mutation admission.
     * Cleanup has its own lifetime and survives cancellation of session workers.
     * Observe [state] for completed cleanup and any retained cleanup failure.
     * The configured cleanup dispatcher must dispatch blocking work off UI threads
     * independently of potentially blocked connector writes.
     * Repeated requests are harmless and preserve the first close event.
     */
    public fun requestClose() {
        requestClosure(TerminalSessionCloseEvent(exitCode = null, failure = null, locallyRequested = true))
    }

    private fun drainResponses() {
        synchronized(mutationLock) {
            outboundWriter.submit {
                while (!isSessionClosed()) {
                    val count = responseReader.readResponseBytes(responseScratch, 0, responseScratch.size)
                    if (count <= 0) break
                    outboundWriter.append(responseScratch, 0, count)
                }
            }
        }
    }

    private fun failWrite(failure: Throwable) {
        requestClosure(
            TerminalSessionCloseEvent(exitCode = null, failure = failure, locallyRequested = false),
        )
    }

    private fun requestClosure(event: TerminalSessionCloseEvent) {
        if (!closingEvent.compareAndSet(null, event)) return
        progressTracker.close()
        // Stop queued writes immediately; cleanup may wait for an in-flight decode.
        outboundJob.cancel(CancellationException("Terminal session closing"))
        val cleanupJob = SupervisorJob()
        CoroutineScope(cleanupJob + cleanupDispatcher).launch {
            try {
                finishClosure(event, propagateFailure = false)
            } finally {
                cleanupJob.cancel()
            }
        }
    }

    private fun transitionToClosed(event: TerminalSessionCloseEvent) {
        if (!closingEvent.compareAndSet(null, event)) return
        progressTracker.close()
        outboundJob.cancel(CancellationException("Terminal session closing"))
        finishClosure(event, propagateFailure = true)
    }

    private fun finishClosure(
        event: TerminalSessionCloseEvent,
        propagateFailure: Boolean,
    ) {
        var failure: Throwable? = event.failure

        fun cleanup(action: () -> Unit) {
            try {
                action()
            } catch (error: Throwable) {
                val previous = failure
                if (previous == null) {
                    failure = error
                } else if (previous !== error) {
                    previous.addSuppressed(error)
                }
            }
        }

        try {
            cleanup { connector.close() }
            cleanup { clipboardReads?.close() }
            cleanup { kittyClipboard?.close() }
            cleanup {
                runtime.shellCompletion
                    .close()
                    ?.let {
                        val cancellation = CancellationException("Terminal session closed")
                        it.deferred.cancel(cancellation)
                        it.retired.cancel(cancellation)
                    }
            }
            cleanup { outboundWriter.close() }
            cleanup {
                synchronized(outboundWriteLock) {
                    trackedKeyboardInput.clear()
                    startupSubmission?.cancel(TerminalStartupCommandStatus.CLOSED)
                }
            }
            cancelSynchronizedOutputTimeout()
            renderRequests.close()
            immediateRenderRequests.close()
            sessionScope.cancel(CancellationException("Terminal session closed"))
            // Serialize against an in-flight publication so it cannot replace
            // this final frame after EOF has been flushed.
            synchronized(mutationAdmission) {
                synchronized(mutationLock) {
                    cleanup { parser.endOfInput() }
                    cleanup { runtime.programStatus.clearTransient() }
                    cleanup { runtime.shellIntegration?.sessionClosed() }
                    cleanup {
                        val request = pendingRenderRequest.get()
                        publishRenderFrame(unpackScrollbackOffset(request), unpackViewportRows(request))
                        mutableRenderGeneration.value = pendingRenderGeneration.incrementAndGet()
                    }
                }
            }
        } finally {
            val completed = if (event.failure == null && failure != null) event.copy(failure = failure) else event
            closingEvent.set(completed)
            mutableState.value = TerminalSessionState.Closed(completed)
        }
        if (propagateFailure && event.failure == null) failure?.let { throw it }
    }

    private fun isSessionClosed(): Boolean = closingEvent.get() != null

    private fun isAcceptingInput(): Boolean = !isSessionClosed() && state.value === TerminalSessionState.Running

    public companion object {
        // A separate elastic I/O view can release connectors even when ordinary
        // I/O workers are all blocked in writes. Keep cleanup concurrent across sessions.
        private val DEFAULT_CLEANUP_DISPATCHER =
            Dispatchers.IO.limitedParallelism(maxOf(64, Runtime.getRuntime().availableProcessors()))
        private val SESSION_COUNTER =
            AtomicInteger(1)
        private const val RESPONSE_BUFFER_SIZE: Int = 1024
        private const val MAX_COMPOUND_INPUT_EVENTS: Int = 256
        private const val NO_RENDER_GENERATION: Long = -1L
        private const val NO_SHELL_COMMAND_LINE_REVISION: Long = -1L
        internal const val RENDER_PUBLICATION_INTERVAL_MS: Long = 16L
        private const val SYNCHRONIZED_OUTPUT_TIMEOUT_MS: Long = 100L

        private fun packRenderRequest(
            scrollbackOffset: Int,
            viewportRows: Int,
        ): Long = (scrollbackOffset.toLong() shl 32) or (viewportRows.toLong() and 0xffff_ffffL)

        private fun unpackScrollbackOffset(request: Long): Int = (request ushr 32).toInt()

        private fun unpackViewportRows(request: Long): Int = request.toInt()

        /**
         * Assembles a production session from a buffer exposing core and render roles.
         *
         * Uses the same services and customization factories as the separate-reader
         * overload. Ownership transfers only after successful construction.
         * Custom factories must not perform I/O or start jobs during construction.
         *
         * @param terminal exclusively owned core buffer and matching render projection.
         * @param connector exclusively owned transport.
         * @param hostEvents accepted metadata/request receiver.
         * @param hostPolicy initial host authorization and bounds.
         * @param inputPolicy initial input-encoding policy.
         * @param kittyKeyboardSupportedFlags flags the host can implement truthfully.
         * @param workerDispatcher non-owned render, metadata and timeout dispatcher.
         * @param startupCommand command deferred until shell prompt readiness, or null.
         * @param ioDispatcher non-owned dispatcher for connector writes and providers.
         * @param modeReportCapabilities implemented host-action mask.
         * @param clipboardReader session-bound clipboard provider, or null.
         * @param clipboardReadTimeSource monotonic clipboard deadline source.
         * @param shellIntegration sole metadata producer, or null.
         * @param inputEncoderFactory creates independent admission and bulk encoders.
         * @param parserFactory custom parser factory; preserve [TerminalGraphicsOutputParser] for session decoding.
         * @return the assembled session, which owns the supplied runtime collaborators.
         * @throws IllegalArgumentException for invalid dimensions, startup without shell integration,
         * incompatible render state or a factory reusing an encoder instance.
         */
        @JvmStatic
        @JvmOverloads
        public fun create(
            terminal: TerminalRenderBuffer,
            connector: TerminalConnector,
            hostEvents: HostEventSink = HostEventSink.NONE,
            hostPolicy: HostPolicy = HostPolicy(),
            inputPolicy: TerminalInputPolicy = TerminalInputPolicy(),
            kittyKeyboardSupportedFlags: Int = KittyKeyboardProgressiveFlag.DEFAULT_HOST_SUPPORTED_MASK,
            workerDispatcher: CoroutineDispatcher = Dispatchers.Default,
            startupCommand: TerminalStartupCommand? = null,
            ioDispatcher: CoroutineDispatcher = Dispatchers.IO,
            modeReportCapabilities: Int = 0,
            clipboardReader: TerminalClipboardReader? = null,
            clipboardReadTimeSource: TimeSource = TimeSource.Monotonic,
            shellIntegration: TerminalShellIntegrationFactory? = null,
            inputEncoderFactory: TerminalInputEncoderFactory? = null,
            parserFactory: TerminalOutputParserFactory? = null,
        ): TerminalSession =
            create(
                terminal = terminal,
                connector = connector,
                hostEvents = hostEvents,
                hostPolicy = hostPolicy,
                inputPolicy = inputPolicy,
                kittyKeyboardSupportedFlags = kittyKeyboardSupportedFlags,
                workerDispatcher = workerDispatcher,
                startupCommand = startupCommand,
                ioDispatcher = ioDispatcher,
                modeReportCapabilities = modeReportCapabilities,
                clipboardReader = clipboardReader,
                clipboardReadTimeSource = clipboardReadTimeSource,
                shellIntegration = shellIntegration,
                inputEncoderFactory = inputEncoderFactory,
                parserFactory = parserFactory,
                cleanupDispatcher = DEFAULT_CLEANUP_DISPATCHER,
            )

        /**
         * Assembles a production session from a buffer exposing core and render roles.
         *
         * Uses the same services and customization factories as the separate-reader
         * overload. Ownership transfers only after successful construction.
         * Custom factories must not perform I/O or start jobs during construction.
         *
         * @param terminal exclusively owned core buffer and matching render projection.
         * @param connector exclusively owned transport.
         * @param hostEvents accepted metadata/request receiver.
         * @param hostPolicy initial host authorization and bounds.
         * @param inputPolicy initial input-encoding policy.
         * @param kittyKeyboardSupportedFlags flags the host can implement truthfully.
         * @param workerDispatcher non-owned render, metadata and timeout dispatcher.
         * @param startupCommand command deferred until shell prompt readiness, or null.
         * @param ioDispatcher non-owned dispatcher for connector writes and providers.
         * @param modeReportCapabilities implemented host-action mask.
         * @param clipboardReader session-bound clipboard provider, or null.
         * @param clipboardReadTimeSource monotonic clipboard deadline source.
         * @param shellIntegration sole metadata producer, or null.
         * @param inputEncoderFactory creates independent admission and bulk encoders.
         * @param parserFactory custom parser factory; preserve [TerminalGraphicsOutputParser] for session decoding.
         * @param cleanupDispatcher non-owned off-UI blocking cleanup dispatcher, independent of connector writes.
         * @return the assembled session, which owns the supplied runtime collaborators.
         * @throws IllegalArgumentException for invalid dimensions, startup without shell integration,
         * incompatible render state or a factory reusing an encoder instance.
         */
        @JvmStatic
        public fun create(
            terminal: TerminalRenderBuffer,
            connector: TerminalConnector,
            hostEvents: HostEventSink = HostEventSink.NONE,
            hostPolicy: HostPolicy = HostPolicy(),
            inputPolicy: TerminalInputPolicy = TerminalInputPolicy(),
            kittyKeyboardSupportedFlags: Int = KittyKeyboardProgressiveFlag.DEFAULT_HOST_SUPPORTED_MASK,
            workerDispatcher: CoroutineDispatcher = Dispatchers.Default,
            startupCommand: TerminalStartupCommand? = null,
            ioDispatcher: CoroutineDispatcher = Dispatchers.IO,
            modeReportCapabilities: Int = 0,
            clipboardReader: TerminalClipboardReader? = null,
            clipboardReadTimeSource: TimeSource = TimeSource.Monotonic,
            shellIntegration: TerminalShellIntegrationFactory? = null,
            inputEncoderFactory: TerminalInputEncoderFactory? = null,
            parserFactory: TerminalOutputParserFactory? = null,
            cleanupDispatcher: CoroutineDispatcher,
        ): TerminalSession =
            create(
                terminal = terminal,
                renderReader = terminal,
                connector = connector,
                hostEvents = hostEvents,
                hostPolicy = hostPolicy,
                inputPolicy = inputPolicy,
                kittyKeyboardSupportedFlags = kittyKeyboardSupportedFlags,
                workerDispatcher = workerDispatcher,
                startupCommand = startupCommand,
                ioDispatcher = ioDispatcher,
                modeReportCapabilities = modeReportCapabilities,
                clipboardReader = clipboardReader,
                clipboardReadTimeSource = clipboardReadTimeSource,
                shellIntegration = shellIntegration,
                inputEncoderFactory = inputEncoderFactory,
                parserFactory = parserFactory,
                cleanupDispatcher = cleanupDispatcher,
            )

        /**
         * Assembles core and render collaborators with session-owned host services.
         *
         * Width must be at least [TerminalBuffers.MIN_WIDTH] and height must be positive.
         * Dimensions are validated before factory calls or connector ownership
         * transfer. The collaborators must describe the same terminal state; equal
         * dimensions alone cannot establish that relationship. Factory failures
         * leave the connector with its caller and start no session workers.
         *
         * @param terminal core buffer transferred to the session's exclusive runtime ownership.
         * @param renderReader render projection of the same core state.
         * @param connector transport connector transferred to the session; closed on every terminal lifecycle path.
         * @param hostEvents metadata events target.
         * @param hostPolicy safety policy.
         * @param inputPolicy key-encoding policy.
         * @param modeReportCapabilities implemented host actions from TerminalHostModeCapability; defaults to none.
         * @param kittyKeyboardSupportedFlags progressive Kitty keyboard flags
         * the active input host can provide truthfully. Defaults to the
         * conservative portable-host profile.
         * @param workerDispatcher non-owned dispatcher used for render publication and timeouts.
         * @param startupCommand optional command submitted once after the selected integration reports prompt readiness.
         * User input before readiness cancels submission.
         * @param ioDispatcher non-owned dispatcher for connector writes, metadata queries, and clipboard providers.
         * @param clipboardReader session-bound clipboard/consent operation, or null for unavailable reads.
         * @param clipboardReadTimeSource monotonic elapsed-time source for clipboard provider and reply-commit deadline checks.
         *   Deterministic tests should share its time domain with the worker dispatcher's delay scheduler.
         *   This does not change the fixed read timeout or other session timers.
         * @param shellIntegration sole shell metadata producer; null leaves shell features unavailable.
         * @param inputEncoderFactory creates independent admission and bulk encoders bound to session-owned output.
         * @param parserFactory customizes parsing using the assembled host sink and its live clipboard budget.
         * Pass both to [TerminalParsers.create] when adding a custom OSC handler.
         * Its callback runs under mutation serialization and may read frames before later output.
         * It must not call mutating session APIs or close the session.
         * @throws IllegalArgumentException when [startupCommand] is supplied without [shellIntegration].
         * @throws IllegalArgumentException when terminal dimensions are invalid, the initial render frame is absent or has incompatible dimensions,
         * or the input factory reuses one encoder instance.
         * @return standard production terminal session.
         */
        @JvmStatic
        @JvmOverloads
        public fun create(
            terminal: TerminalBuffer,
            renderReader: TerminalRenderFrameReader,
            connector: TerminalConnector,
            hostEvents: HostEventSink = HostEventSink.NONE,
            hostPolicy: HostPolicy = HostPolicy(),
            inputPolicy: TerminalInputPolicy = TerminalInputPolicy(),
            kittyKeyboardSupportedFlags: Int = KittyKeyboardProgressiveFlag.DEFAULT_HOST_SUPPORTED_MASK,
            workerDispatcher: CoroutineDispatcher = Dispatchers.Default,
            startupCommand: TerminalStartupCommand? = null,
            ioDispatcher: CoroutineDispatcher = Dispatchers.IO,
            modeReportCapabilities: Int = 0,
            clipboardReader: TerminalClipboardReader? = null,
            clipboardReadTimeSource: TimeSource = TimeSource.Monotonic,
            shellIntegration: TerminalShellIntegrationFactory? = null,
            inputEncoderFactory: TerminalInputEncoderFactory? = null,
            parserFactory: TerminalOutputParserFactory? = null,
        ): TerminalSession =
            create(
                terminal = terminal,
                renderReader = renderReader,
                connector = connector,
                hostEvents = hostEvents,
                hostPolicy = hostPolicy,
                inputPolicy = inputPolicy,
                kittyKeyboardSupportedFlags = kittyKeyboardSupportedFlags,
                workerDispatcher = workerDispatcher,
                startupCommand = startupCommand,
                ioDispatcher = ioDispatcher,
                modeReportCapabilities = modeReportCapabilities,
                clipboardReader = clipboardReader,
                clipboardReadTimeSource = clipboardReadTimeSource,
                shellIntegration = shellIntegration,
                inputEncoderFactory = inputEncoderFactory,
                parserFactory = parserFactory,
                cleanupDispatcher = DEFAULT_CLEANUP_DISPATCHER,
            )

        /**
         * Assembles core and render collaborators with session-owned host services.
         *
         * Width must be at least [TerminalBuffers.MIN_WIDTH] and height must be positive.
         * Dimensions are validated before factory calls or connector ownership
         * transfer. The collaborators must describe the same terminal state; equal
         * dimensions alone cannot establish that relationship. Factory failures
         * leave the connector with its caller and start no session workers.
         *
         * @param terminal core buffer transferred to the session's exclusive runtime ownership.
         * @param renderReader render projection of the same core state.
         * @param connector transport connector transferred to the session; closed on every terminal lifecycle path.
         * @param hostEvents metadata events target.
         * @param hostPolicy safety policy.
         * @param inputPolicy key-encoding policy.
         * @param modeReportCapabilities implemented host actions from TerminalHostModeCapability; defaults to none.
         * @param kittyKeyboardSupportedFlags progressive Kitty keyboard flags
         * the active input host can provide truthfully. Defaults to the
         * conservative portable-host profile.
         * @param workerDispatcher non-owned dispatcher used for render publication and timeouts.
         * @param startupCommand optional command submitted once after the selected integration reports prompt readiness.
         * User input before readiness cancels submission.
         * @param ioDispatcher non-owned dispatcher for connector writes, metadata queries, and clipboard providers.
         * @param clipboardReader session-bound clipboard/consent operation, or null for unavailable reads.
         * @param clipboardReadTimeSource monotonic elapsed-time source for clipboard provider and reply-commit deadline checks.
         *   Deterministic tests should share its time domain with the worker dispatcher's delay scheduler.
         *   This does not change the fixed read timeout or other session timers.
         * @param shellIntegration sole shell metadata producer; null leaves shell features unavailable.
         * @param inputEncoderFactory creates independent admission and bulk encoders bound to session-owned output.
         * @param cleanupDispatcher non-owned dispatcher for asynchronous shutdown, independent
         * of blocked connector writes. Must execute blocking cleanup off UI threads.
         * @param parserFactory customizes parsing using the assembled host sink and its live clipboard budget.
         * Pass both to [TerminalParsers.create] when adding a custom OSC handler.
         * Its callback runs under mutation serialization and may read frames before later output.
         * It must not call mutating session APIs or close the session.
         * @throws IllegalArgumentException when [startupCommand] is supplied without [shellIntegration].
         * @throws IllegalArgumentException when terminal dimensions are invalid, the initial render frame is absent or has incompatible dimensions,
         * or the input factory reuses one encoder instance.
         * @return standard production terminal session.
         */
        @JvmStatic
        public fun create(
            terminal: TerminalBuffer,
            renderReader: TerminalRenderFrameReader,
            connector: TerminalConnector,
            hostEvents: HostEventSink = HostEventSink.NONE,
            hostPolicy: HostPolicy = HostPolicy(),
            inputPolicy: TerminalInputPolicy = TerminalInputPolicy(),
            kittyKeyboardSupportedFlags: Int = KittyKeyboardProgressiveFlag.DEFAULT_HOST_SUPPORTED_MASK,
            workerDispatcher: CoroutineDispatcher = Dispatchers.Default,
            startupCommand: TerminalStartupCommand? = null,
            ioDispatcher: CoroutineDispatcher = Dispatchers.IO,
            modeReportCapabilities: Int = 0,
            clipboardReader: TerminalClipboardReader? = null,
            clipboardReadTimeSource: TimeSource = TimeSource.Monotonic,
            shellIntegration: TerminalShellIntegrationFactory? = null,
            inputEncoderFactory: TerminalInputEncoderFactory? = null,
            parserFactory: TerminalOutputParserFactory? = null,
            cleanupDispatcher: CoroutineDispatcher,
        ): TerminalSession {
            require(terminal.width >= TerminalBuffers.MIN_WIDTH) {
                "terminal width must be at least ${TerminalBuffers.MIN_WIDTH}, got ${terminal.width}"
            }
            require(terminal.height > 0) { "terminal height must be positive, got ${terminal.height}" }
            require(startupCommand == null || shellIntegration != null) {
                "startupCommand requires a shell integration that supplies prompt readiness"
            }
            val outboundWriteLock = Any()
            var suppliedFrame = false
            renderReader.readRenderFrame { frame ->
                require(frame.columns == terminal.width && frame.rows == terminal.height) {
                    "renderReader dimensions must match terminal dimensions"
                }
                suppliedFrame = true
            }
            require(suppliedFrame) { "renderReader must supply an initial frame" }
            val renderPublisher = TerminalRenderPublisher(terminal.width, terminal.height)
            val runtime = SessionRuntime(renderReader, renderPublisher, shellIntegration)
            val recordingHostEvents =
                SessionHostEventSink(
                    delegate = hostEvents,
                    shellIntegration = runtime.shellIntegration,
                    programStatus = runtime.programStatus,
                )
            val sink =
                HostCommandAdapter(
                    terminal,
                    recordingHostEvents,
                    hostPolicy,
                    kittyKeyboardSupportedFlags,
                    modeReportCapabilities = modeReportCapabilities,
                    defaultBackarrowSendsBackspace = inputPolicy.backspacePolicy == BackspacePolicy.BACKSPACE,
                )
            val parser =
                parserFactory?.create(sink, sink::clipboardWriteLimitBytes)
                    ?: runtime.shellIntegration?.let { integration ->
                        TerminalParsers.create(
                            sink,
                            sink::clipboardWriteLimitBytes,
                            integration.customOscPayloadLimitBytes,
                            integration::observeCustomOsc,
                        )
                    } ?: TerminalParsers.create(sink, clipboardWriteLimitBytes = sink::clipboardWriteLimitBytes)
            if (hostPolicy.terminalResponsePolicy == HostControlPolicy.DENY) terminal.clearResponseBytes()

            val session =
                TerminalSession(
                    terminal = terminal,
                    runtime = runtime,
                    responseReader = terminal,
                    connector = connector,
                    parser = parser,
                    inputEncoderFactory = inputEncoderFactory,
                    hyperlinkResolver = TerminalHyperlinkResolver(sink::hyperlinkUri),
                    outboundWriteLock = outboundWriteLock,
                    hostCommandAdapter = sink,
                    inputPolicy = inputPolicy,
                    workerDispatcher = workerDispatcher,
                    ioDispatcher = ioDispatcher,
                    startupCommand = startupCommand,
                    cleanupDispatcher = cleanupDispatcher,
                )
            val clipboardReads =
                ClipboardReadHandler(
                    scope = session.sessionScope,
                    ioDispatcher = ioDispatcher,
                    lock = outboundWriteLock,
                    writer = session.outboundWriter,
                    output = { session.streamingOutput },
                    reader = clipboardReader,
                    policy = { sink.currentPolicy },
                    isClosed = session::isSessionClosed,
                    audit = hostEvents::terminalClipboardReadCompleted,
                    timeSource = clipboardReadTimeSource,
                )
            session.clipboardReads = clipboardReads
            val kittyClipboard =
                KittyClipboardHandler(
                    scope = session.sessionScope,
                    ioDispatcher = ioDispatcher,
                    lock = outboundWriteLock,
                    writer = session.outboundWriter,
                    output = { session.streamingOutput },
                    policy = { sink.currentPolicy },
                    isClosed = session::isSessionClosed,
                    provider = hostEvents::accessMimeClipboard,
                    timeSource = clipboardReadTimeSource,
                )
            session.kittyClipboard = kittyClipboard
            recordingHostEvents.progressReport = { state, percentage ->
                if (!session.isClosed) session.progressTracker.update(state, percentage)
            }
            recordingHostEvents.resizeConnector = session::resizeConnector
            recordingHostEvents.clipboardReadRequest = { request ->
                session.drainResponses()
                clipboardReads.request(request)
            }
            recordingHostEvents.kittyClipboardPacket = { packet ->
                session.drainResponses()
                kittyClipboard.accept(packet)
            }
            recordingHostEvents.onGlyphProtocol = { command, repliesAllowed ->
                if (repliesAllowed) session.drainResponses()
                session.glyphProtocol.accept(command, repliesAllowed, session.glyphReplyOutput)
            }
            recordingHostEvents.onClearGlyphGlossary = session.glyphProtocol::reset
            recordingHostEvents.cancelKittyClipboardUpload = kittyClipboard::cancelUpload
            recordingHostEvents.cancelKittyPasteAuthorization = { kittyClipboard.discardPasteAuthorization() }
            return session
        }
    }
}

/**
 * Session-scoped borrowed-frame view contributing the session-local resize
 * sequence while delegating every other member, including core buffer-phase and
 * resize-clear provenance, to the wrapped source frame. Legacy readers without
 * provenance keep their interface defaults (unavailable, never resize-cleared).
 */
private class SessionRenderFrame(
    delegate: TerminalRenderFrame,
    override val resizeSequence: Long,
) : TerminalRenderFrame by delegate

private class SessionRuntime(
    val reader: TerminalRenderFrameReader,
    val publisher: TerminalRenderPublisher,
    factory: TerminalShellIntegrationFactory?,
) {
    val mutationLock = Any()
    val renderGeneration = MutableStateFlow(-1L)
    val programStatus = ProgramStatusTracker()
    val shellCompletion = TerminalShellCompletionChannel(mutationLock)
    val shellIntegration =
        factory?.create(
            TerminalShellIntegrationContext(mutationLock, reader, publisher, renderGeneration.asStateFlow(), shellCompletion),
        )
    val shellState = shellIntegration?.state ?: TerminalShellIntegrationState()
}

private class SessionHostEventSink(
    private val delegate: HostEventSink,
    private val shellIntegration: TerminalShellIntegration?,
    private val programStatus: ProgramStatusTracker,
) : HostEventSink {
    override val supportsProgramStatus: Boolean get() = true
    override val programResumeCapture get() = delegate.programResumeCapture

    var progressReport: ((TerminalProgressState, Int) -> Unit)? = null
    var resizeConnector: ((Int, Int) -> Unit)? = null
    var clipboardReadRequest: ((TerminalClipboardReadRequest) -> Unit)? = null
    var kittyClipboardPacket: ((TerminalKittyClipboardPacket) -> Unit)? = null
    var onGlyphProtocol: ((TerminalGlyphCommand, Boolean) -> Unit)? = null
    var onClearGlyphGlossary: (() -> Unit)? = null

    override fun glyphProtocol(
        command: TerminalGlyphCommand,
        repliesAllowed: Boolean,
    ) {
        onGlyphProtocol?.invoke(command, repliesAllowed)
    }

    override fun clearGlyphGlossary() {
        onClearGlyphGlossary?.invoke()
    }

    var cancelKittyClipboardUpload: (() -> Unit)? = null
    var cancelKittyPasteAuthorization: (() -> Unit)? = null

    override fun terminalKittyClipboardPacket(packet: TerminalKittyClipboardPacket) {
        checkNotNull(kittyClipboardPacket).invoke(packet)
    }

    override fun discardKittyPasteAuthorization() {
        checkNotNull(cancelKittyPasteAuthorization).invoke()
    }

    override fun discardKittyClipboardUpload() {
        checkNotNull(cancelKittyClipboardUpload).invoke()
    }

    override fun terminalClipboardReadRequested(request: TerminalClipboardReadRequest) {
        checkNotNull(clipboardReadRequest).invoke(request)
    }

    override fun paletteChanged(palette: TerminalColorPalette) = delegate.paletteChanged(palette)

    override fun hyperlinkRegistered(
        hyperlinkId: Int,
        uri: String,
        id: String?,
    ) = delegate.hyperlinkRegistered(hyperlinkId, uri, id)

    override fun hyperlinkRemoved(hyperlinkId: Int) = delegate.hyperlinkRemoved(hyperlinkId)

    override fun hyperlinksCleared() = delegate.hyperlinksCleared()

    override fun bell() {
        delegate.bell()
    }

    override fun iconTitleChanged(title: String) {
        delegate.iconTitleChanged(title)
    }

    override fun windowTitleChanged(title: String) {
        delegate.windowTitleChanged(title)
    }

    override fun currentWorkingDirectoryChanged(uri: String) {
        shellIntegration?.observeWorkingDirectory(uri)
        delegate.currentWorkingDirectoryChanged(uri)
    }

    override fun resizeWindow(
        rows: Int,
        columns: Int,
    ) {
        delegate.resizeWindow(rows, columns)
    }

    override fun resizeForColumnMode(
        rows: Int,
        columns: Int,
    ) {
        checkNotNull(resizeConnector).invoke(columns, rows)
    }

    override fun columnModeChanged(
        rows: Int,
        columns: Int,
    ) {
        delegate.columnModeChanged(rows, columns)
    }

    override fun moveWindow(
        x: Int,
        y: Int,
    ) {
        delegate.moveWindow(x, y)
    }

    override fun minimizeWindow() {
        delegate.minimizeWindow()
    }

    override fun deminimizeWindow() {
        delegate.deminimizeWindow()
    }

    override fun raiseWindow() {
        delegate.raiseWindow()
    }

    override fun lowerWindow() {
        delegate.lowerWindow()
    }

    override fun setMaximized(maximize: Boolean) {
        delegate.setMaximized(maximize)
    }

    override fun shellIntegrationMarker(event: ShellIntegrationEvent) {
        if (event.marker == ShellIntegrationMarker.PROMPT_START) programStatus.clearTransient()
        shellIntegration?.observeShellMarker(event)
        delegate.shellIntegrationMarker(event)
    }

    override fun showNotification(
        title: String,
        body: String,
        level: NotificationLevel,
    ) {
        delegate.showNotification(title, body, level)
    }

    override fun progressChanged(
        state: TerminalProgressState,
        percentage: Int,
    ) {
        checkNotNull(progressReport).invoke(state, percentage)
        delegate.progressChanged(state, percentage)
    }

    override fun programStatusUpdated(update: TerminalProgramStatusUpdate) {
        programStatus.update(update)
        delegate.programStatusUpdated(update)
    }

    override fun terminalClipboardRequest(event: TerminalClipboardAuditEvent) {
        delegate.terminalClipboardRequest(event)
    }

    override fun terminalClipboardWrite(event: TerminalClipboardWriteEvent) {
        delegate.terminalClipboardWrite(event)
    }

    override fun terminalClipboardPrompt(event: TerminalClipboardPromptEvent) {
        delegate.terminalClipboardPrompt(event)
    }
}
