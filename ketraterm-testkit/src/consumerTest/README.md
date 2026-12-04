# Published library consumers

These fixtures verify the supported libraries as an external application would:
from staged Maven artifacts, through exported dependencies and public APIs.
They are a separate Gradle build copied into testkit's `build/published-consumers`
directory; source-project substitution and testkit's classpath are not used.
The parent build serializes all invocations of this shared fixture, including
source checks and retained-client runtime preparation, even under `--parallel`.

Run from the repository root with JDK 25. The minimum-version fixtures use a
Java 21 toolchain, which Gradle can provision. Use `gradlew.bat` on Windows.
Dependency resolution needs access to the configured Gradle/Maven repositories
unless those artifacts are cached. These checks need no Node.js, native PTY,
window system, or IDE installation: Swing runs headlessly and PTY callers use an
in-memory pty4j process implementation.

```text
./gradlew :ketraterm-testkit:publishedConsumerTest
```

`publishedConsumerTest` is part of `:ketraterm-testkit:check` and the root
`publicationChecks` aggregate. It includes both source-consumer verification and
[compiled-client upgrades](#compiled-client-upgrades).

## Source-consumer verification

The fixture projects reach the supported JVM libraries and the headless and
Swing dependency entry points through one declared KetraTerm dependency per
project. The fixture must not repair a missing export by declaring additional
library dependencies. Kotlin and Java callers compile and run in four combinations:

| JDK | Kotlin compiler and stdlib | Resolution metadata |
| --- | --- | --- |
| 25 | Current root Kotlin plugin version | Gradle module metadata |
| 25 | Current root Kotlin plugin version | POM only |
| 21 | 2.3.20 | Gradle module metadata |
| 21 | 2.3.20 | POM only |

POM-only cases disable Gradle metadata redirection. Outputs are separated by
JDK, compiler, and metadata mode. KetraTerm coordinates resolve exclusively from
`build/library-publication-repository`; third-party libraries resolve from Maven
Central. The parent build stages the actual Maven publications, including
snapshot metadata, before invoking the fixture. These tasks do not upload to a
remote repository or use Maven Local. Release-mode staging requires signing,
just as release delivery does.

Verification covers:

- Parsed text, core reads, XTVERSION from Kotlin and Java, external parser sinks,
  host observers, render readers, completion results, shell metadata, and host composition.
- Swing construction and binding on the EDT, detector discovery and refresh,
  provider cancellation on unbind, and host ownership of session/transport.
- PNG decoding through the published session, placement copying, and immutable
  image retention after deletion, without adding codec dependencies. The headless
  consumer also checks malformed-image recovery and exact replies with
  `java.desktop` unavailable. `verifyHeadlessDependencies` inspects every resolved
  runtime JAR with JDK `jdeps` and rejects desktop references or unresolved classes.
- Product source labels and search presentation through Kotlin and Java APIs;
  provider and suggestion configuration across construction and unbinding.
- Exported pty4j types, constructor defaults, resize forwarding, and connector
  destruction without starting a native process.
- Workspace profiles, Java listener defaults, immutable launch options, and
  empty-workspace cleanup without starting a native process.
- Session completion from Kotlin and Java with `java.desktop` unavailable.
- Completion-learning persistence, hydration, and reset through a caller-owned
  coroutine lifecycle and temporary files.
- BOM version alignment and an empty BOM-only runtime graph; entry-point graphs
  and absence of unwanted optional/product dependencies.

`extractSwingReadmeExample` extracts the uniquely marked Kotlin fence in
[ketraterm-ui-swing/README.md](../../../ketraterm-ui-swing/README.md) into the staged
Swing consumer. Missing or duplicate markers fail extraction; API drift fails
compilation. Its smoke runs on the EDT, verifies off-EDT rejection, exercises
both documented construction orders, disposes the views, and checks that their
host-owned session remains open.

`verifyPublicationBoundary` rejects product, benchmark, and testkit publications
at the requested version and mixed library versions in runtime graphs. Parser
and core consumers must stay free of UI/native hosting. The base Swing consumer
must stay free of optional PTY, OSC, workspace, and completion implementations.
Workspace and completion persistence have isolated Kotlin and Java consumers;
they remain optional dependencies of embedding hosts.

`TerminalLibraryConsumerCompilationTest`, run by ordinary testkit `test`,
separately invokes Java compilation against exported project API variants.
It does not replace the artifact-based source-consumer checks above.

The [complete host example](../../../ketraterm-examples/host-integration/README.md) has a separate artifact-only build.
`verifyHostIntegrationExample` compiles it and runs its headless integration tests from the staged repository.
The publication gate includes this check.

## Packaging verification

```text
./gradlew :ketraterm-testkit:publicationVerificationTest
```

This separate task checks the staged repository's artifacts, metadata, packaged
sources and API documentation, checksums, and required signatures. It is included
in root `publicationChecks`, rather than testkit's ordinary `test` task or
`publishedConsumerTest`.

## Compiled-client upgrades

```text
./gradlew :ketraterm-testkit:compiledClientUpgradeTest
```

Fourteen tracked `baseline/*.jar` clients run against the current staged runtime
publications in both metadata modes and with the current Kotlin runtime and
Kotlin 2.4.0. This produces 52 successful-client cases. Inventory checks require
a retained JAR and provenance for every source consumer. Class- and method-removal
controls verify linkage failures for parser, workspace, and completion persistence.

Runtime resolution does not compile client sources. Child JVMs load the retained
client jars plus current library publications, without testkit classes or current
fixture outputs. Provenance validates each jar's SHA-256. A Java launcher checks
the loaded Kotlin version and its code-source jar before invoking the retained
main; process deadlines bound hangs. These are Maven stdlib cases, not execution
inside an IDE's packaged runtime.

Retained callers exercise Kotlin defaults and data-class calls, Java overloads,
external implementations and inherited interface defaults, mode-bit values,
inline render leases, callback failure and buffer recycling, completion Flow,
clipboard replies, and optional host composition. They cover representative
executed boundaries; ABI snapshots check declarations separately. Passing these
cases does not establish compatibility with every earlier 0.x release.

Workspace and completion-persistence clients were compiled against Maven Central
`0.5.0` artifacts; their provenance records that release and repository. They
exercise Java/Kotlin constructors, defaults and copies, listener defaults, and
persistence recording, feedback, hydration, reset, and shutdown.

The shell-launch client starts with the new API. Its provenance identifies the reviewed working tree.

### Updating a retained baseline

Use this task only after an intentional compatibility decision:

```text
./gradlew :ketraterm-testkit:recordCompiledClientBaseline
```

It compiles the checked-in fixture sources against current staged publications
and replaces deterministic client jars and provenance in
`src/consumerTest/baseline`. Provenance records the working-tree basis, base
revision, source and dependency hashes, compiler, and JDK target/toolchain.
`-PcompiledClientBaselineRevision=<base-revision>` overrides the default HEAD
basis; hashes still identify the actual inputs, including reviewed uncommitted
changes.

To record only selected clients against an immutable Maven Central release:

```text
./gradlew :ketraterm-testkit:recordCompiledClientBaseline "-PcompiledClientBaselineModules=workspace,completion-persistence" "-PcompiledClientBaselineVersion=0.5.0"
```

Unselected baseline files are preserved. Without a release version, recording
uses current staged publications and marks its basis as `reviewed-working-tree`.
Released artifacts are marked `published-release`; their hashes remain recorded.

Review client sources, jars, provenance, and ABI changes together. Run formatting,
`publishedConsumerTest`, and the owning modules' `checkKotlinAbi` tasks before
accepting a replacement. Ordinary verification must never re-record clients to
hide an upgrade failure. Current source fixtures may evolve independently of
retained binary inputs.

The baseline has intentionally changed during development construction,
configuration, reader-ownership, and suggestion-lifecycle migrations. Their
review decisions and compatibility limits belong in the
[compatibility guide](../../../docs/library/compatibility.md#verification-and-baseline-changes),
[configuration guide](../../../docs/library/configuration.md), and
[reader-ownership guide](../../../docs/library/render-ownership.md). The retained
jars and provenance define the current baseline; historical review counts do not.
