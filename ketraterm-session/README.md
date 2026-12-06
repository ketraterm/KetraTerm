# KetraTerm Session (`:ketraterm-session`)

`TerminalSession` connects a transport connector to parsing, terminal state,
input encoding, and render publication. It serializes terminal mutation and
orders application input, terminal replies, and startup input through one
bounded writer. It has no dependency on Swing or a PTY implementation.

For local processes, use the [PTY module](../ketraterm-pty/README.md). For an
existing transport, supply a [`TerminalConnector`](../ketraterm-transport-api/README.md)
as shown below. See the [root README](../README.md) for dependency selection.

The session and its runtime dependencies are independent of AWT, Swing,
`java.desktop`, and frontend SDKs. PNG decoding is available in headless use;
render consumers receive immutable ARGB pixels and own conversion to their
frontend's graphics types. See the [graphics contract](../docs/development/kitty-graphics-contract.md#decoder-boundary-and-ordering).

## Usage

This example runs an already-created connector until closure. `copyFrame` copies
the borrowed frame into storage owned by the renderer; it must return promptly
and retain neither the cache nor its arrays.

```kotlin
import io.github.ketraterm.core.TerminalBuffers
import io.github.ketraterm.render.cache.TerminalRenderCache
import io.github.ketraterm.session.TerminalSession
import io.github.ketraterm.session.TerminalSessionCloseEvent
import io.github.ketraterm.session.TerminalSessionState
import io.github.ketraterm.transport.TerminalConnector
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.flow.filterIsInstance
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch

suspend fun runTerminal(
    connector: TerminalConnector,
    copyFrame: (TerminalRenderCache) -> Unit,
): TerminalSessionCloseEvent = coroutineScope {
    val terminal = TerminalBuffers.create(width = 80, height = 24)
    val session = TerminalSession.create(terminal = terminal, connector = connector)
    val frames = launch {
        session.renderGeneration.collect {
            session.readPublishedFrame(copyFrame)
        }
    }
    try {
        session.start()
        session.requestRender(scrollbackOffset = 0)
        session.state.filterIsInstance<TerminalSessionState.Closed>().first().event
    } finally {
        frames.cancel()
        session.close()
    }
}
```

The connector owns inbound delivery. Do not also feed bytes into the session
from another producer. `start` is synchronous and permits one attempt; it may
block in the connector. Input is accepted only after connector startup succeeds.
Startup failure closes the session and rethrows the failure.

`start()` uses the current grid, preserving viewport dimensions and pixel geometry
installed before startup. Use `start(columns, rows)` when startup should explicitly
replace the cell dimensions.

Successful construction transfers exclusive runtime access to the mutable
terminal and connector. Configure the core before assembly; afterward, use
session APIs for input, settings, and frame reads. A failed `create` leaves the
connector with its caller. Session closure cancels session workers but does not
close the supplied dispatchers or cancel consumer collection scopes.

`hostNotificationsAllowed` reads the active session notification permission
without waiting for terminal mutation. It becomes false when closure starts and
is false for caller-owned parsers without a session-managed host adapter. Recheck
this snapshot immediately before deferred notification delivery.

## Application progress

`progress` retains OSC 9;4 presentation hints from the standard `create` pipeline
as immutable `TerminalProgress` snapshots. Read `.value` or collect the flow in a
consumer-owned scope. It needs no shell integration or render subscription;
intermediate/equal states may be conflated. `HostPolicy.progressPolicy` governs acceptance independently of title permission.
Hidden reports, RIS, revocation, closure and five-minute inactivity clear
`progress`. See the [progress contract](../docs/reference/protocol.md#progress-reporting)
for numeric conventions, lifecycle and custom-assembly responsibilities.

## Program status

`programStatuses` exposes the current immutable list of OSC 7501 records
from the standard `create` pipeline, newest first. Collect it for status UI
or read its current value on demand. Completion and error records remain
available after session closure. See [program status](../docs/reference/protocol.md#program-status)
for policy, record lifetime, and handling report text.

## Input and lifecycle

Use `submitInput` with semantic key, mouse, focus, paste, or text-replacement
events. A list of events is admitted as one operation whose bytes cannot
interleave with later input or replies. `submitBytes` is for trusted, already
encoded host input: it copies the requested slice without paste framing or
sanitization. Existing `encode*` methods use the same admission path and discard
its result.

Keyboard adapters that observe press, repeat, and release can use
`submitTrackedKey` and `releaseTrackedKeys` to preserve the key lifecycle
across focus and protocol changes. See [tracked keyboard input](docs/session-concurrency-locks.md#tracked-keyboard-input).

`TerminalInputAdmission.ACCEPTED` means queue admission. It does not confirm a
connector write or shell execution, and includes empty or mode-suppressed input.
Other results distinguish incomplete startup, closure, and capacity exhaustion.
Capacity exhaustion closes the session without admitting the rejected operation.
Transport failure or closure can interrupt accepted output; bytes are not retried.
See [admission and ordering](docs/session-concurrency-locks.md#admission-and-ordering)
for budgets and conditional editing.

Observe `state` for `Created`, `Running`, and retained `Closed(event)`.
`isClosed` becomes true when shutdown starts; `Closed` is published after cleanup
and final-frame publication have been attempted. State flows do not complete on
closure, so consumers own cancellation of their collectors. Calls to `close`
are idempotent, but a concurrent close can return before the first close finishes.

UI disposal can call `requestClose()`: it claims termination immediately and runs
cleanup on `cleanupDispatcher`, independently of blocked connector writes.
Its default is a shared elastic I/O view with a separate parallelism limit.
Observe `Closed` for completion and cleanup failures. Custom dispatchers must run
blocking work off the UI thread independently of connector writes. Tests using
controlled dispatchers should inject this dispatcher as well as the worker and
I/O dispatchers.

Retained output remains readable after closure. See
[closed-session presentation](docs/session-concurrency-locks.md#closed-session-presentation).

## Rendering and local operations

Terminal settings, host policy, geometry and local `clearBuffer()` calls are
synchronous and can wait for image decoding. Run them off UI threads through an
ordered owner, then report completion to the UI. Use `withMutationAdmission` to
recheck a captured binding/request token after the wait. Its callbacks must not
access UI state or wait for UI work. Frame reads, ordinary input, and input/paste
policy updates remain available during decode. Connectors must deliver output
off UI threads, including output delivered synchronously during `start`.

`readRenderFrame` borrows live terminal data under mutation serialization.
`readPublishedFrame` borrows the latest copied cache and returns null before the
first publication. Both are safe from any thread, including after closure.
Read or copy only within the callback; do not retain borrowed storage, mutate it,
wait for UI work, close the session, or reenter session mutation.

`renderGeneration` identifies successful publications. `requestRender` replaces
the session's requested viewport; one session has one published viewport.
Independent scroll positions cannot share that publication. A synchronous frame
read with an explicit offset does not change the published viewport.
See [render scheduling](docs/asynchronous-render-coalescing.md).

`resizeViewport` returns the new scrollback offset, history size, and discarded
row baseline together; apply the complete result when preserving scroll position.
Resize may block in the connector and is not a barrier for queued input.
Session construction, start, resize, and expected-grid pixel updates require at
least `TerminalBuffers.MIN_WIDTH` (2) columns and one row. Invalid geometry is
rejected before session mutation or connector operations.
The five-argument `tryResizeViewport` overload accepts text-area pixel width and
height along with the grid dimensions and viewport offset. Supply the measured
cell area excluding padding; either zero means pixels are unavailable. The
existing grid-only resize methods preserve pixels for an unchanged grid and
report unknown pixels when the grid changes. Swing supplies its
measured cell area automatically. Subscribed mode 2048 reports are admitted
after successful core and connector resize, through the ordered writer.
Failed resizes can be retried with the same geometry; completion reports the
current size once if the subscription and policy still permit it.
`tryUpdateViewportPixels` performs a pixel-only update only when its expected
grid still matches core and no resize is unfinished. A false result leaves
state untouched; use `tryResizeViewport` and adopt its complete anchor instead.
`setThemePalette` similarly admits subscribed mode 2031 reports after host theme
updates. See the [change-report contract](../docs/reference/protocol.md#change-reports).
`clearBuffer` clears the active screen and history without sending connector input
or resetting the parser. It returns false after shutdown begins. See the
[clear contract](docs/session-concurrency-locks.md#local-buffer-clear) before
retaining selection or shell anchors across a clear.

## Completed command output

Use `commandOutputText` off the UI thread to capture bounded command context for
an external suggestion provider or another consumer:

```kotlin
import io.github.ketraterm.session.TerminalCommandOutputText
import io.github.ketraterm.session.TerminalSession

fun recentOutput(session: TerminalSession, recordId: Int): TerminalCommandOutputText? =
    session.commandOutputText(recordId, maxChars = 32_768, maxRows = 256)
```

The result contains `text`, `truncated` (caller limits omitted retained output),
and `historyIncomplete` (a recorded range boundary is missing). Limits select the
tail of the output, count UTF-16 code units and physical rows, and preserve stored
graphemes. Soft wraps are joined; hard breaks and interior spaces are preserved,
while terminal padding and trailing spaces at hard line ends are omitted.

`TerminalShellIntegrationFactory.host` and
[`OscShellIntegration`](../ketraterm-shell-integration/README.md) share bounded
extraction from neutral command anchors. Custom producers can delegate to
`TerminalShellIntegrationContext.commandOutputText` or supply their own output policy.
A custom producer's null result remains authoritative.

The method returns `null` when unsupported, unfinished, unknown, fully evicted,
or otherwise unavailable. Empty, untruncated text requires known empty output.
A character limit too small for the final grapheme returns empty text with
`truncated = true`. The shared implementation reads the primary buffer and returns
`null` while the alternate screen is active. Retained output remains readable after closure.

This is rendered terminal text, including overwrites, rather than a complete
transcript or separate stdout/stderr streams. Metadata and text retention are
independently bounded. Use existing command metadata for CWD, exit code, and
timing; treat an unavailable field as unknown.

The call serializes with terminal mutation and sends no input. Do not invoke it
inside borrowed frame/cache callbacks. From a command-finished listener, enqueue
work on a consumer-owned background dispatcher: a reentrant call during an output
batch returns `null`, and later queued work may observe eviction. Retain the
listener's immutable metadata when needed, and close its registration with the
consumer's lifetime.

## Host-owned shell integration

A plain session has no shell metadata producer. An embedding host can supply its
bounded terminal-facing timeline, versioned editing state, and prompt readiness:

```kotlin
import io.github.ketraterm.core.TerminalBuffers
import io.github.ketraterm.session.TerminalSession
import io.github.ketraterm.session.TerminalShellCommandLineState
import io.github.ketraterm.session.TerminalShellIntegrationFactory
import io.github.ketraterm.session.TerminalShellIntegrationState
import io.github.ketraterm.transport.TerminalConnector
import kotlinx.coroutines.flow.StateFlow

fun createHostSession(
    connector: TerminalConnector,
    shellState: TerminalShellIntegrationState,
    commandLine: TerminalShellCommandLineState,
    promptReady: StateFlow<Boolean>,
): TerminalSession = TerminalSession.create(
    terminal = TerminalBuffers.create(width = 80, height = 24),
    connector = connector,
    shellIntegration = TerminalShellIntegrationFactory.host(
        state = shellState,
        commandLine = commandLine,
        promptReady = promptReady,
    ),
)
```

Use a distinct projection per session and publish metadata in output order.
The host factory refreshes `TerminalShellIntegrationState` line ordering after
output and resize. Custom producers using this model with render line IDs must
call `updateLineOrder(context)` from `outputProcessed`, under session mutation
serialization. Stable identities are not row numbers; unavailable anchors after
row rearrangement produce unknown ranges.
`commandDurationMillis(recordId)` reports monotonic elapsed time for explicitly
completed commands, independently of metadata wall-clock timestamps. Capture it
in a command-finished listener before later bounded eviction. Custom shell views
may return null when elapsed time is unavailable.
Publish unknown editing state as null. For asynchronous suggestions, capture
`captureCommandEdit()` and submit with `submitInput(expected, events)` so stale
edits are rejected. For stepwise edits, `awaitCommandEditAfterInput(expected, text)`
waits for the accepted text and returns fresh authority only while that admission's
input, geometry, and metadata remain current; callers own cancellation of the wait.
If native confirmation is required, pass that same context to
`confirmCommandEdit(expected)` and proceed only when it returns true. Capable
producers read only the editor buffer, without running candidate completers;
other producers fall back to a full native query. Use
`requestShellCompletions(expected)` when native candidates are needed. A native query
does not count as a user edit. Its confirmed buffer remains valid across terminal
repaints and unrelated metadata; real input, producer editing or lifecycle changes,
resize, cancellation, and closure still invalidate it. Use
`isCommandEditCurrent(expected)` to check retained authority without sending input;
a current provisional context still requires native confirmation before editing.
A failed query can make a fresh capture require confirmation even when the raw
screen snapshot appears complete.
When capture is temporarily unavailable, observe
`commandEditChanges` and retry the capture; render publication alone does not
signal that pending writes have retired. If the editor provides an exact operation for clearing text
before the cursor, pass its key sequence as `prefixResetKeys` to the host factory.
The captured context retains that capability alongside the command text. See
[conditional edits](docs/session-concurrency-locks.md#conditional-command-edits)
and the [producer contract](docs/session-concurrency-locks.md#selected-shell-integration).

## KetraTerm's optional producer

Add [`ketraterm-shell-integration`](../ketraterm-shell-integration/README.md) and
select `OscShellIntegration` through `shellIntegration` when launching a shell
with compatible hooks. Factory selection does not install shell scripts.
## Registered glyphs

`SwingTerminal` enables [Glyph Protocol](../docs/reference/protocol.md#glyph-protocol)
support for its bound session. A custom frontend can opt in by calling
`session.attachGlyphRenderer()` on a session assembled with `TerminalSession.create`.
Keep the returned `AutoCloseable` for the renderer's lifetime and close it on
unbind. The session advertises support while at least one renderer is attached,
subject to terminal-response policy.

Use `session.readPublishedFrame { frame -> … }` to read the copied cells and
`frame.registeredGlyphs` together. The glossary maps codepoints to read-only
outlines and placement metrics. Observe `session.renderGeneration` for frame
invalidation. `session.registeredGlyphs` separately exposes the latest published
glossary to consumers that only need glyph metadata.

Use the cell's resolved foreground and retain its original codepoint for text
operations. Embedders with precomputed font coverage can pass a fast,
thread-safe callback to `attachGlyphRenderer`.

## Custom assembly

`TerminalSession.create(terminal, renderReader, connector)` supports separate core
and render collaborators describing the same state. Initial frame dimensions
are checked before ownership transfers; matching dimensions alone do not prove
that the collaborators share state.

`inputEncoderFactory` creates independent admission and streaming encoders with
session-owned mode sources, output sinks, and input policy. `parserFactory`
receives the assembled command sink and live clipboard-write budget. Pass both
to `TerminalParsers.create` when adding a custom OSC handler so built-in services
remain wired. Factories must create fresh instances without I/O or background jobs.
See [ordered custom OSC handling](docs/session-concurrency-locks.md#ordered-custom-osc-handling).

The low-level constructor accepts caller-assembled parser, response reader,
render publisher, and host adapter. The caller owns their consistent wiring;
the session does not wrap an already-built parser. Use standard `create` assembly
unless that wiring must be supplied independently.

OSC 52 clipboard reads use an optional `TerminalClipboardReader`. The host owns
consent and native access; session owns permission checks, deadlines, and bounded
reply commitment. A missing provider produces an empty reply when replies are
permitted. See [clipboard lifetime](docs/session-concurrency-locks.md#clipboard-read-lifetime-and-output-commitment).

OSC 5522 uses `HostEventSink.accessMimeClipboard` for MIME type listing, reading,
and atomic writes. The provider handles consent and native access. Embedders
can enable `TerminalHostModeCapability.KITTY_PASTE_EVENTS` when their provider
supports `TerminalMimeClipboardRequest.PasteSnapshot`. A replaceable view owns a
`session.createClipboardPasteScope()` and closes it when unbinding. Call its
`requestPaste()` from a trusted gesture and use the ordinary text paste path
if it returns false. See the [MIME clipboard lifetime](docs/session-concurrency-locks.md#mime-clipboard-lifetime).

For maintainer ownership and validation entry points, see [Module.md](Module.md).
