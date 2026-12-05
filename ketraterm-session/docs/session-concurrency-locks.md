# Session concurrency and locking invariants

This guide defines session ordering, ownership, and callback contracts. For
construction and consumer entry points, start with the [README](../README.md).

Inbound byte consumption and parser/core mutation are synchronous. Ordinary
input encoding and response copying run on the submitting thread. Paste,
replacement, and compound events retain their source and admission-time
modes/policy for background encoding. One session coroutine performs all
ordered connector writes on the I/O dispatcher.

## Retained monitors

| Boundary | Protected work | Consumer obligation |
| --- | --- | --- |
| Mutation admission gate | Complete ingress batches, including decoding, and host/core mutations | Run synchronous setters, geometry and clear off UI threads; recheck request validity at admission. |
| `mutationLock` | Parser/core mutation, resize, and live-frame reads | Copy borrowed frames inside the callback; do not reenter mutation. |
| `outboundWriteLock` | Admission encoder scratch, input policy, startup state, and queue admission/draining | Admit a complete input operation or reply batch atomically. |
| Publisher lease lock | Render-buffer ownership and recycling | Access published caches only through a scoped read. |

Acquire mutation admission before mutation, then outbound when all are needed.
Frame reads and ordinary input do not acquire mutation admission. Input/paste
policy setters retain outbound serialization only.
Conditional editing acquires mutation, the producer revision guard, then
outbound. A custom producer must never acquire terminal mutation while holding
an independent revision guard.

Connector writes and bulk encoding run outside these monitors. The writer copies
ring bytes into its own scratch under outbound serialization, then releases the
monitor before calling `write`. That scratch remains worker-owned until the
synchronous connector call returns.

`TerminalConnector` promises serial, ordered delivery of borrowed ranges, and
`onBytes` consumes each range before returning. At a graphics decode yield it
retains mutation admission and the remaining borrowed range, releases mutation,
decodes synchronously, then reacquires mutation to commit/reply before later bytes.
No additional ingress copy, graphics queue or deferred placement is involved.
`withMutationAdmission` rechecks a host owner's validity inside this same gate.
An accepted protocol host callback may map synchronously back to a setter, such
as applying a CSI 8 window resize: its ingress thread already owns admission and
mutation. It must not reenter byte parsing or clear the buffer, wait for the EDT,
or close the session.
Monitor sections never suspend. Frame/cache callbacks must return promptly,
retain no borrowed storage, and neither close the session nor reenter mutation
or publication. Holding a published cache lease can delay recycling and closure.

## Admission and ordering

`submitBytes(bytes, offset, length)` copies exactly the selected range before
returning. Keep that range stable during the call; it may be reused afterward.
Overflow-safe slice validation runs before lifecycle checks and throws
`IllegalArgumentException` without changing the session. Default length is the
remaining range after `offset`. These bytes are trusted host input and receive
no decoding, sanitization, or paste framing.

`submitInput(event)` accepts an immutable semantic event. A list overload copies
a stable caller-supplied list and reserves one compound operation. All list events
use one mode/policy snapshot and cannot interleave with later input or replies.
Use the conditional overload for shell revision validation.

Ordinary admission returns `ACCEPTED`, `NOT_RUNNING`, `CLOSED`, or
`CAPACITY_EXCEEDED`. Empty and mode/policy-suppressed input is accepted while
running; it may emit no bytes. Capacity rejection admits no part of the operation
and closes the session through its failure channel. Existing `encode*` methods
use this path and discard the result. Encoder argument failures propagate with
staged ordinary bytes rolled back.

Concurrent producers are ordered by queue admission, not wall-clock call start:

1. Inbound parsing runs under mutation serialization.
2. Core replies are drained through reusable 1 KiB scratch into one transactional
   byte admission; scratch bytes are copied before reuse.
3. Ready startup input follows the current parser batch and replies as one
   transaction including its final Enter.
4. Ordinary events and exact bytes enter the same ring. Failed transactions
   preserve earlier committed operations.
5. Bulk operations reserve their position among ring transactions and capture
   input modes/policy once. Later changes affect later admissions.
6. The worker writes earlier ring bytes, streams each bulk operation completely,
   then consumes later work. A bulk operation may span multiple native calls,
   but its Delete, Backspace, and paste phases stay contiguous.

Writer signalling follows release of admission serialization, including with an
eager I/O dispatcher. Committed ring-byte counters locate bulk operations without
per-key markers; bulk bytes themselves do not enter those counters.

### Tracked keyboard input

Use `submitTrackedKey(source, event)` for a held key with a stable identity.
The source object and key identify the press through repeats and release.
Continue to use `submitInput` for one-shot keys and committed text.

The default encoder returns a report for presses that have later wire phases.
The session retains that report through repeats and release, so later phases
use the original representation with current modifier metadata. A repeat
after a keyboard reporting change closes the earlier report and begins a new
press in the same outbound operation. When a press emitted text or a legacy
sequence, later repeats can start a fresh report and release emits no bytes.
Custom input encoders can implement `TerminalKeyReportEncoder` to supply the
same behavior. Other custom encoders receive tracked phases through
`encodeKey` with the corresponding mode snapshot.

Swing keeps the initial press owner through repeat and release. On focus loss
or detachment, it calls `releaseTrackedKeys(source)` before sending the focus
report or detaching the session. This closes held keys in reverse press order
in one outbound operation. Swing discards incomplete typed keystrokes.

## Conditional command edits

Capture `captureCommandEdit()` before requesting or calculating asynchronous
suggestions. It returns null unless the session is running, the writer is idle,
no output batch is in progress (including a graphics decode yield),
an editing snapshot is available, and the selected producer supports
synchronized revision checks. Submit the resulting semantic events with
`submitInput(expected, events)` using that same context.

Use `commandEditChanges` to await another capture opportunity. This conflated
flow includes an initial sample and observes input admission, render publication,
producer revisions, outbound write retirement, and session lifecycle. Recheck the desired
command and perform `captureCommandEdit()` on each wakeup; the notification
does not reserve input or guarantee that capture succeeds. Rendering and editor
revisions alone are insufficient: the final prompt can be rendered while a
connector write is still active, with no later screen change when it retires.
Collectors own cancellation and must stop waiting when the session closes.

For a conditional edit that will be continued in steps, `awaitCommandEditAfterInput`
waits for an exact full-text/end-cursor acknowledgement and returns a fresh token.
The original token carries the successful nonempty admission's input and metadata
receipt. Later input, geometry changes, metadata changes, or shutdown reject that
receipt even if observations are conflated or text later returns to the same value.
Cancellation of the consumed token does not retract admitted input or its receipt.
This observational wait sends no input; callers own its coroutine cancellation.

Admission wakeups do not invalidate retained contexts or cancel in-flight native
queries. A query's own write retirement is an opportunity to recheck capture,
not evidence that the buffer changed. Writer idleness never acknowledges remote
shell processing.

The producer distinguishes editing authority from command observation.
`withCommandLine` guards its authoritative editing revision, current snapshot,
prefix-reset keys, and `commandLineObservationRevision`. Host-owned state advances
the authoritative revision on every assignment, including equal assignments and
changes away from and back to the same value. The OSC producer advances authority
for prompt, lifecycle, and editing-capability changes; its observation revision
tracks the command projection reconstructed from terminal cells. Observation must
update under the same guard before a conditional check uses the new snapshot. Notifications are
published afterward and may be conflated; delivery is not the authority boundary.
The OSC producer starts synchronous observation tracking at its first conditional
capture, then updates it after each processed output batch and guarded editing
read. This tracking does not depend on a UI subscriber or render publication.

Final validation and queue reservation share mutation, producer, and outbound
serialization. Without native confirmation, a context must retain its input and
geometry revisions, producer authority, observation revision, snapshot, and
prefix-reset keys. Metadata that leaves this command observation unchanged does
not invalidate it. A changed observation cannot become current again merely
because later output reconstructs equal text.

Ordinary semantic input encoded synchronously advances the editing input revision
when encoding emits bytes, except for key releases. Win32 and Kitty key-up
reports preserve the editing context while retaining their position in the
outbound queue. Bulk and compound operations that contain other input
conservatively advance the revision when reserving outbound work because their
encoding happens later. Native completion chords and terminal protocol replies
do not advance the editing input revision. Empty input has the event-specific
rules described by the API.

Interactive consumers use `requestShellCompletions(expected)` with the context
captured before provider work. The native reply must confirm that context's exact
buffer and cursor without intervening input, producer-authority or geometry
changes. A successful receipt preserves that authority across repainting, cursor
redraw packets, title changes, and unrelated metadata. Render generations, output
packet boundaries, and screen-observation revisions do not identify the native
editor's buffer. Real input, a new prompt or editing capability, resize, local
clear, cancellation, or closure still invalidates the context. A custom producer's
authoritative assignments also invalidate it.

`isCommandEditCurrent(expected)` checks retained authority without reserving input
or sending a query. A provisional context can be current before confirmation;
`submitInput` still requires its successful native receipt. Never recapture merely
to make an old replacement pass. A caller that only collects candidates can use
`requestShellCompletions(commandLine, cursorOffset)`.

Starting a native query clears the earlier receipt and requires a successful
confirmation for that editing generation: custom completers can change the shell
buffer. Conditional edits are blocked while any native query is pending. A failed,
mismatched, or abandoned query cannot fall back to ordinary screen-derived
admission, even when the screen snapshot looks complete. Recapturing or observing
different text does not remove this requirement. A successful receipt must
confirm the requested buffer; new input, producer authority, geometry, or reset
capability starts a different editing generation. `isCommandEditCurrent` describes
request viability: pending confirmation remains viable, but an earlier complete
context becomes invalid after its confirmation fails. A fresh request can capture
a context marked `requiresShellConfirmation` even when the raw screen snapshot
looks complete. It must obtain a successful native reply before publishing or
admitting an edit; recapture alone does not restore permission.

Pending-query selection and request-frame admission share mutation, producer, and
outbound serialization. Concurrent callers share one native query only for the
same current editing authority and command/cursor. The query itself does not
consume that authority. Results complete outside session locks. Each caller owns
its wait; cancelling one caller does not cancel another's shared query. If all
callers cancel before the reply, it can no longer confirm an edit, but the pending
wire slot remains reserved until a reply or prompt invalidation. A request for a
different context, or one following an abandoned query, waits for retirement and
revalidates before sending another query. Waiting and execution share each
caller's [native completion deadline](../../docs/reference/protocol.md#private-powershell-completion-metadata).
Local primary-buffer clear retires an invalidated query without waiting for
further shell output. Closure cancels both response and retirement waiters.

The session assigns positive request IDs that remain unique across all prompt
epochs in its lifetime. A custom producer supplies a request encoder to
`TerminalShellCompletionChannel.ready`; it receives that ID and returns one to
64 semantic input events carrying it to the shell. The encoder runs synchronously
under session serialization and must be bounded, nonblocking, and non-reentrant.
The producer must return the same ID in `respond`; independently counting shell
invocations cannot correlate queued requests across prompt changes. Protocol
framing belongs to the producer, while the session owns ID allocation and ordered
admission.

A screen-derived snapshot with `requiresShellConfirmation` contains only the
prompt-to-cursor prefix: visible text after the cursor may be a shell prediction
or a real editable suffix. Query the native completer before publishing suggestions.
Only an exact buffer and cursor match confirms the prefix; real suffixes, including
whitespace, fail confirmation. Conditional admission rejects unconfirmed contexts.
Candidate collection reuses a provisional context's native result while its
editing authority and requested buffer remain current, even if the screen
projection is temporarily unavailable, different, or no longer provisional.
A context first queried as a complete snapshot invokes the completer again on
later explicit requests. Confirmation also permits a fresh capture of that same
context and expires under the checks above.

Rejection returns `STALE_CONTEXT`, `UNSUPPORTED_CONTEXT`, `CANCELLED`, or the
usual lifecycle result, with no edit prefix or capacity reservation. Valid edits
use the ordinary bounded compound queue. Callers still own editor semantics:
UTF-16 text offsets do not determine the shell's deletion units.

A producer may supply `commandLinePrefixResetKeys`: up to four semantic key events
that clear text before the cursor without executing it or changing the suffix.
The default is empty. Capture detaches these keys as `expected.prefixResetKeys`;
admission rejects the edit if the producer's sequence has changed. Hosts can pass
the sequence to the versioned `TerminalShellIntegrationFactory.host` overload.

Host-owned projections should use `TerminalShellCommandLineState`. Its assignments
and session checks share a guard. The StateFlow-only host factory remains readable
but cannot provide conditional contexts. A custom producer may implement
`withCommandLine`; hold its guard for the entire callback, publish notifications
outside it, and obey the lock order above.

Publish null whenever pending host/shell input makes the model untrustworthy.
An idle writer does not acknowledge remote processing. `expected.cancel()` rejects
future checks, but cancellation racing admission can lose and cannot retract
accepted bytes. Response-dependent callers must stop waiting on session closure.

The default session-backed Swing suggestion path captures before provider work,
confirms provisional snapshots before collecting results, and validates
replacement boundaries before conditional admission. When a prefix
reset is available and the snapshot ends at the cursor, it sends that sequence
and pastes the edited prefix as one compound input. The resulting prefix must be
single-line and control-free; unsafe replay is rejected without sending input.
Other contexts use the existing
grapheme-based Delete/Backspace plan. Accepted feedback means admission, not shell
acknowledgement or an atomic remote compare-and-replace. Shell-side changes after
confirmation are outside the local admission transaction. A host-managed popup
must capture its own context. Calling the
default handler without its captured Swing request throws `IllegalStateException`;
custom handlers own their editing and feedback contract.

## Bounds and backpressure

| Resource | Bound | Accounting |
| --- | --- | --- |
| Ordinary byte ring | 16 KiB initially; 8 MiB maximum | Committed input/reply bytes waiting for the writer |
| Writer scratch | 16 KiB | Reused for synchronous connector writes |
| Bulk operations | 16 outstanding | Includes active encoding/writing |
| Bulk work | 16,777,216 units | Retained UTF-16 source units and deletion actions, with at least one unit per compound event |
| Compound event count | 256 per operation | Shares bulk operation/work budgets |
| Owned clipboard reply | One reservation, at most 8 MiB | Complete wire-byte size; separate from ring and bulk budgets |

Ring growth temporarily retains the old array while copying. Bulk source text
can occupy at most 32 MiB of character storage; encoded expansion streams through
bounded encoder scratch instead of a full output array. Event/operation bounds
also limit retained references. Standalone empty paste, empty replacement with
no deletions, and empty lists need no bulk reservation.

A slow connector backpressures the worker, while producers may admit more work
within remaining budgets. Non-suspending input APIs never wait for capacity.
Exhaustion fails closed rather than dropping accepted input or admitting a prefix.
A later transport failure or close can still interrupt active output. Payload
storage is reused, but bulk requests and coroutine/channel scheduling can allocate;
the complete input path is not allocation-free.

## Acceptance and lifecycle

`start` claims one attempt under the connector lifecycle monitor. State remains
`Created` and input admission returns `NOT_RUNNING` until `connector.start`
returns successfully. Synchronous startup output is parsed and replies are queued,
but the writer has not started. `Running` is then published before writer startup;
reentrant observers can admit input behind already queued replies. Failure or
closure during startup discards pending work and does not publish `Running`.

The no-argument `start()` preserves the current grid and pixel metadata;
`start(columns, rows)` explicitly applies the supplied cell dimensions. Both
size the connector under mutation serialization before allowing startup output.
An admitted viewport resize therefore cannot be overwritten by a stale size
captured before startup acquired mutation admission. The mutation boundary is
released before `connector.start`, allowing synchronous output and graphics decoding.

Initial response denial, or denial while still `Created`, discards core replies
queued before session ownership. Replies already admitted under an allowed
runtime policy retain their ordinary output order.

`ACCEPTED` and startup `SUBMITTED` mean admission, not write completion. A
connector `write` synchronously consumes or copies its supplied range. Custom
encoder factories create independent admission and bulk instances bound to
session-owned modes/output. Calls and policy updates serialize per instance;
the two instances may execute concurrently. Rejected admission-encoder policy
updates leave the session policy and reported Backarrow default unchanged.

Capacity exhaustion, transport failure, and unexpected writer cancellation close
the session, retain the first termination event, and discard pending output.
A failed write or bulk encoder may already have sent a prefix; it is never retried.
Cancellation after shutdown was claimed preserves the earlier event. Observe
`Closed.event.failure` for the initiating failure; cleanup failures are suppressed
on that cause. Local cleanup failures propagate from `close` after cleanup attempts.

Response-dependent hosts must not wait after rejected admission and must cancel
waiting on closure, including closure immediately after acceptance. Cancelling a
host wait does not retract queued output. There is no per-operation cancellation
or write-completion receipt. Admission racing shutdown may return `ACCEPTED`
although its work is discarded; calls observing shutdown return `CLOSED`.

Resize synchronously follows mutation serialization and may block in the
connector. It has no queue position and is not a flush barrier: accepted input
may be written after a later resize returns. Closure rejects later resize
admissions. An admitted connector resize can overlap disposal. Connector cleanup
starts without waiting for that resize; EOF and final publication still wait
for admitted mutation to finish. Resize never takes the startup lifecycle lock
while holding mutation.

The geometry overload records grid and text-area pixel dimensions together
under mutation serialization. Grid-only resize preserves pixels for an unchanged
grid and records unavailable pixels when the grid changes.
Subscribed in-band resize replies are drained into the ordinary ordered writer
after successful core and connector resize. Host theme updates likewise drain
subscribed color-scheme replies before releasing mutation serialization. These
reports do not make resize an input flush barrier. Host policy publication and
automatic-report generation share session mutation serialization; denied
reports are never queued for a later permission change. A failed metadata read
or connector resize discards the resize's uncommitted report while preserving
previously admitted replies and the original exception. The session remains
running under the existing recoverable resize-failure contract.

An unfinished resize retains primitive completion/report flags, not queued
response bytes. A successful retry regenerates any missed report from current
geometry only if no new resize report was produced, and rechecks subscription
and permission. Retargeting a retry reports the final geometry once.
`tryUpdateViewportPixels` checks the expected grid and resize completion under
the same mutation lock before updating pixel metadata. A mismatch leaves state
untouched so presentation owners can perform a full resize and adopt its
viewport/history anchor; matching pixel-only updates do not resize the connector.

Close claims termination, cancels the outbound worker, calls the connector before taking cleanup monitors,
drops pending output, cancels session jobs, finalizes parser EOF, and attempts
final publication. It does not join a writer blocked in a native call. Connectors
must tolerate concurrent close; coroutine cancellation alone cannot interrupt
arbitrary native work. Bulk output checks cancellation/closure before each chunk,
but a native call already entered can finish. Scratch is cleared when the worker
unwinds; active source ownership lasts until its callback returns.

`isClosed` reports the start of shutdown. `state` retains `Closed` after cleanup
and final publication have been attempted. A repeated or concurrent close can
return before that first shutdown completes. Session flows do not complete on
closure; their collectors retain responsibility for their own lifetime.

`requestClose` and failure-triggered closure perform cleanup asynchronously on
`cleanupDispatcher`, independently of connector writes and session-worker cancellation.
The dispatcher must run blocking work off UI threads.
The default cleanup dispatcher is a shared elastic I/O view with its own parallelism
limit, so blocked writes cannot exhaust its dispatch capacity. Custom cleanup
dispatchers must preserve that independence. Cancellation stops queued output
before cleanup gets scheduled; a native write already entered can finish.
Cleanup failures are retained in `Closed.event.failure`, including local asynchronous
shutdown. Synchronous local `close` also propagates them. Connector closure can
interrupt startup's synchronous output; startup must tolerate that race and never
publish `Running` afterward. Decoded images finishing after termination are discarded.

## Local buffer clear

`clearBuffer()` synchronously clears the active screen and history under mutation
serialization. It returns true before start or while running, and false after
closure wins admission. An admitted clear can finish during closure. Calls follow
lock admission order rather than call start time.

Cursor position, modes, pen, margins, tab stops, saved cursor, and inactive buffer
remain unchanged. Pending wrap is cancelled; blank cells use current erase
attributes. This local library operation sends no connector input and does not
reset the parser, so incomplete escape/UTF-8 sequences continue with later bytes.
It has no outbound queue position or flush effect. Ctrl+L remains application input.

`TerminalWriter.eraseBuffer` reuses built-in core storage and releases erased
clusters. New line identities and history generation invalidate old ranges and
conditional edit contexts. Swing invalidates affected selection/search when the
changed frame applies, preserving the search query and rejecting scans across
history replacement. Normal synchronized-output rules still govern publication.

The selected producer receives `bufferCleared` after mutation and before later
output, under mutation serialization and outside the frame lease. Its failure
propagates after the committed clear; render invalidation still runs. The OSC
producer drops erased primary anchors/editing extraction while preserving the
directory; alternate clearing leaves primary metadata intact.

Host-owned metadata remains authoritative. Hosts must clear or reanchor erased
terminal identities, optionally through a custom producer's ordered callback.
Editor text can remain valid because clearing does not change shell input.

## Closed-session presentation

Closure freezes terminal state after admitted mutation and parser EOF.
`resize` and `resizeViewport` reject closure; `tryResizeViewport` returns null
when closure wins admission. Invalid dimensions are validated first, and other
collaborator failures still throw. Admitted core reflow can finish during closure.

After completed `Closed` state, Swing projects retained frames without terminal
or connector resize. Width clips columns without reflow. Height shows a
bottom-anchored window across retained history and grid rows; offsets count all
rows above that window, including hidden final grid rows. A scrolled view keeps
its top row where new bounds permit.

Columns, line identities, attributes, palette, and final active buffer remain
frozen. Font changes preserve cell coordinates and selection. Mouse input routes
locally despite retained application-tracking modes. An alternate buffer retains
only its final grid; closure does not restore primary content. View changes use
synchronized retained reads and do not advance publication generation. Disposal
releases view work and binding without restarting or closing transport again.

## Selected shell integration

Session selects one `TerminalShellIntegrationFactory` before output starts.
Standard `create` dispatches parsed shell events to it. Low-level construction
leaves custom-parser wiring to the caller. No factory means no recorder/extractor.
Factory creation must not start jobs, I/O, or subscriptions.

Protocol producers use `TerminalShellIntegrationContext` for serialized terminal
reads and scoped published-cache access. Synchronous protocol callbacks execute
under mutation serialization. Host adapters normally use
`TerminalShellIntegrationFactory.host`; their supplied view is the only
terminal-facing timeline/directory authority and is not supplemented by OSC.

Hosts serialize semantic publications after matching terminal output, capture
stable line IDs before later bytes, and refresh live-grid editing anchors after
geometry changes. Thread-safe model storage alone does not order notifications
from concurrent producers. Use distinct projections per session.

`outputProcessed` runs under mutation serialization after parser batches and
resizes. Producers backed by `TerminalShellIntegrationState` and render identities
refresh spatial ranges there with `updateLineOrder(context)`; the host factory does
this automatically. The model acquires its storage lock only after entering the
terminal boundary. Wrapped rows can share an identity, and numeric IDs do not
establish row order. Missing or ambiguous anchors after rearrangement stay unknown.

Metadata `revision` is conflated invalidation state. Command-finished listeners
deliver completed records synchronously outside the model lock. Directory
listeners report future changed URIs without replay and suppress equal URIs;
read `currentWorkingDirectoryUri()` for the initial value. Return promptly and
close listener registrations with the consumer. Synchronous final updates can
arrive before immediate transport closure cancels session workers.

Startup requires explicit prompt readiness. It can arrive without output, but
submission waits for successful transport startup and the current parser batch
and replies. Admission rechecks readiness and primary-buffer state. Key presses,
nonempty paste, replacement, closure, or successful submission end the startup
attempt. Readiness observation stops when submission or cancellation finishes.
Closing the session stops its observations without clearing metadata or
cancelling host flows.

### Terminal command-line concurrency scope

`activeShellCommandLine` reads the selected producer's snapshot; host snapshots
need no terminal mutation lock, while protocol producers may use serialized grid
reads. A null host assignment invalidates its editing authority. A transient null
screen observation alone does not revoke a native-confirmed buffer; use
`isCommandEditCurrent` for a retained request. Host text bounds and remote
acknowledgement remain host responsibilities. Every versioned host assignment
advances its guarded revision, even if equal; intermediate observed revisions may
conflate.

`activeShellCommandLineRevision` reports changes to text, cursor, availability, and
producer context changes. The OSC producer includes prompt authority and native
editing capabilities, even when the visible command is unchanged. The flow shares
one session-worker subscription while collected. The last collector leaving stops
that notification subscription and resets the retained revision; a later collector samples the
current source. Reading `value` alone
does not start tracking. Closure makes active editing unavailable and cancels
session tracking, but consumer state-flow collection does not complete.
Conditional edit admission uses the guard described above, independently of
render scheduling or debouncing.

## Ordered custom OSC handling

Install `TerminalCustomOscHandler` through `parserFactory` and forward its
supplied sink and clipboard budget to `TerminalParsers.create`. Preceding output
is complete before the callback; later bytes are consumed only after it returns.
The callback may read a session frame and publish metadata at that line identity.
The host owns interpretation, permissions, retained payload copies, and handler
cleanup. This works with host-owned shell metadata or without a shell producer.

Built-in OSC commands retain their services and gates and never fall through,
including malformed or denied requests. Follow the handler KDoc for borrowed
payload limits and recovery. Callbacks must not wait for UI work, mutate/close
the session, or recursively feed output. Parser/session output reentry throws.

Parser or callback failures propagate unchanged from the input call, including
cancellation. The connector must stop delivery and report `onError`; session
then closes with that cause. PTY connectors provide this routing. Concurrent
close waits for admitted parsing; EOF discards incomplete OSC.

## Clipboard read lifetime and output commitment

The host validates selectors before admission. Session drains prior core replies
before admitting a clipboard query, including queries in the same parser chunk.
A session-bound suspending provider runs on the I/O dispatcher outside parser/input
monitors. The provider owns consent, selector resolution, host readiness, and
native access. Input and unrelated replies continue while it waits.

One request occupies the slot until its reply is retired and its provider job
actually completes. Cancelling non-cooperative native work does not free that
slot. Product adapters must also bound native work across sessions and retain
platform context; session cannot bound provider-internal allocations.

Admission starts an eight-second monotonic deadline. The timer uses the worker
dispatcher independently of blocking I/O; access and commitment also check elapsed
time. At expiry, an empty denial is admitted only if the writer is idle. Busy
output causes silence. Its commitment deadline is 8.1 seconds after admission;
delayed timers/dispatchers do not extend that 100 ms window. Expired queued data
and late timeout replies are discarded.

A single owned reply reservation is capped at 8 MiB of complete wire bytes,
separate from ring and bulk budgets. Validation combines that cap with the
host's `maxDecodedBytes` before allocation; the default raw limit is 1 MiB.
Only Base64 payload storage is retained; temporary UTF-8 storage is cleared.
The writer consumes the reply directly in bounded ranges rather than through
the ring. Cancellation releases queued payload; active writing retains ownership
until its exactly-once release callback.

Host policy publication and reply commitment share outbound serialization,
with mutation first when both are required. Read denial, Allow-to-Ask changes,
response-family denial, and lowered byte limits retire pending work permanently.
A later Allow cannot revive it. Before the first native write, commitment checks
permissions and elapsed time. Thereafter policy changes cannot retract framing:
the reply finishes unless transport failure or closure aborts it. Native writes
remain outside the monitor, and closure prevents later chunks.

Execution audits contain validated selectors and outcome, never clipboard text.
Callbacks may run on workers and must be thread-safe, prompt, and non-reentrant.
Provider exceptions become content-free failure outcomes without logging their
messages. An admission audit does not prove provider execution or written output.

## MIME clipboard lifetime

OSC 5522 accumulates one bounded write per session. A complete transfer enters
native access through the same admission path as a MIME read. The session keeps
the operation slot until the provider returns and the ordered reply retires.
The host owns consent and platform access. It can publish all MIME
representations as one clipboard update.

The outbound lock serializes transfer admission, policy revocation, and reply
commitment. Provider work and reply encoding run on the I/O dispatcher.
One data reply reserves the shared owned-reply slot. Small status frames have
a separate bounded reservation and use the same writer ordering. Data and paste
offers start only while their policy and deadline hold. At expiry the session
cancels the provider and queues a failure status when replies are allowed.
An admitted completion status can wait for the writer. Once a reply starts,
the writer finishes its framing unless the connector closes.

A Kitty paste gesture submits a snapshot request through the same admission path.
Its offer uses a separate bounded writer slot so the client can request data
while the offer is leaving the writer. On commitment, the snapshot and one-time
password move to the session grant under the outbound lock. One authenticated
read takes ownership of that snapshot without any further native access.
Expiry, replacement, mode reset, binding disposal, policy or host consent
revocation, and session close erase retained snapshot bytes. See [MIME clipboard limits](../../docs/reference/protocol.md#kitty-mime-clipboard).

## Tests

Use testkit connectors with controlled schedulers for ordering and lifetime tests.
An eager I/O dispatcher is suitable for byte fixtures, but scheduling tests need
one controlled scheduler or explicit entered/release/completed handshakes.
Submission return and fake-process exit do not prove queued output was written.
PTY reply tests must keep the child alive until expected output completes.
