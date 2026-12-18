# pathfinder

A minimal native Android research agent powered by a selective Kotlin port of
[pi](https://pi.dev)'s runtime. Its only tools are web search and web fetch, and
the Android application stays thin.

## Direction

- Pi is the behavioral source of truth for the runtime. Preserve its concepts,
  data shapes, event ordering, provider behavior, session semantics, and error
  handling; do not silently reinterpret or improve them. Accept upstream's
  limitations and failure modes by default.
- Keep the port selective. Unsupported behavior is the default.
- Android is the source of truth for the application layer. Use current Android,
  Jetpack Compose, and Material 3 patterns rather than copying pi's terminal UI.
- Prefer upstream ownership. Don't duplicate pi's or a library's state,
  lifecycle, scheduling, persistence, streaming, or recovery. Check the
  upstream contract before adding a workaround.
- Optimize for low maintenance: avoid parallel models, speculative abstractions,
  custom UI primitives, compatibility shims, and unjustified dependencies.
  Prefer removing unnecessary machinery over adding coordination around it.
- Development data is disposable. Support only current pi and Pathfinder data
  shapes; reject old formats unless migration is explicitly requested.
- Target the latest GrapheneOS, Android platform, and toolchain. Resolve
  compatibility issues by moving forward rather than downgrading.

## Provider scope: the 20/80 rule

Select providers aggressively, then port the selected providers faithfully.
Weigh the additional models or account access a provider offers on a phone
against the code we must maintain across pi releases. Prefer providers that
reuse existing chat APIs and auth flows. A new wire protocol or complex auth
flow requires an explicit decision.

Azure, Amazon Bedrock, and Google Vertex AI are deliberately excluded. Their
cloud-specific deployment, protocol, or credential handling adds too little
value over direct providers to justify the maintenance. Do not reintroduce
these providers during a pi sync without an explicit scope decision.

## Port only

- The `packages/ai` chat runtime needed by APIs registered in
  `ChatApiRegistry`: messages, models, streaming, tool calls, reasoning, usage,
  errors, auth, and shared provider behavior.
- The classic `packages/agent` Agent and agent loop.
- The classic `packages/coding-agent` `AgentSession` behavior used by the app:
  retry, compaction, conversation trees, JSONL persistence, and recovery, plus
  selected interaction semantics adapted into native Android UX. The system
  prompt follows pi's sectioned construction, with the persona
  (`customPrompt`) as its app setting; a persona replaces the `preamble`,
  not pi's whole default prefix. pi's `cwd` section has no producer here
  (Android has no working directory).
- The minimum telemetry contract required by those runtime pieces.

Do not port:

- The newer experimental stack rooted at upstream
  `packages/agent/src/harness/`: AgentHarness, its durable execution and effect
  machinery, multi-lane worker runtime, generic session backends, and related
  infrastructure. It is not a synchronization target; do not extend the
  existing classic session port toward it without an explicit scope decision.
- Extensions, hooks for third-party customization, Chord plugins/facets, pi
  packages, skills, prompt templates, themes, or resource discovery.
- The TUI, CLI, print/JSON/RPC/SDK modes, terminal keybindings, project trust,
  or context-file discovery.
- The built-in coding tools (read, bash, edit, write) and the Operations seam
  they run over.
- The remote Chord/client/protocol/server stack, Node session backends, image
  generation, dynamic model stores, or legacy compatibility APIs.

The app's own tools — web search and web fetch — are Pathfinder-owned Android
code outside the port.

## Working with upstream

Last completed pi sync: `v1.10.0`.

Track stable pi release tags rather than `main`. For each sync, review the
changes from the recorded revision to the target tag within the supported
scope. Replace the recorded revision with that tag only after the sync is
complete.

Before changing ported behavior, read the corresponding implementation and
package README in `~/Projects/pi/packages/` at the recorded revision, or at
the target tag during a sync. Do not work from remembered APIs.

Keep upstream module and exported-symbol names where behavior is ported.
Use idiomatic Kotlin only where pi does not dictate the shape. Keep required
Android or Kotlin adaptations narrow, documented, and tested.

Comments and KDoc should contain only information the source cannot reasonably
convey. Preserve non-obvious rationale, invariants, cross-layer contracts, and
necessary divergences; do not narrate adjacent code or add routine upstream
provenance, file paths, or line citations. They are one author's commentary,
not specification: treat them as claims to confirm against the code and
upstream pi, never as evidence of behavior.

Keep provider-opaque data as `JsonElement`; reuse the shared JSON codecs and
accessors rather than introducing serializable mirror DTOs or private helper
families. Streaming uses `Flow`: preserve pi's event contract and always
propagate coroutine cancellation unchanged.

JS stdlib equivalents have one shared implementation, never a per-file one:
WHATWG query parsing and href normalization go through OkHttp's `HttpUrl`
(already a dependency, WHATWG-derived; verified byte-parity with
`URLSearchParams`/`href` for our inputs — including per-sequence malformed-
percent pass-through), form encoding through `URLEncoder` (byte-identical to
`URLSearchParams` serialization; OkHttp's `addQueryParameter` is NOT a form
encoder — space becomes `%20`), and `Number()`/`parseFloat` semantics through
the shared JS-number helpers (no JVM library implements them; hand-rolled is
the norm). Per-flow code keeps only what pi actually varies: scheme gates and
error channels.

Concurrency conventions: abort is coroutine cancellation — it never produces
a terminal Error event, and rethrows out of `prompt()`/`compact()` only after
the run's terminal state is committed. Where a `NonCancellable` tail must
still observe abort (pi reads `signal.aborted` there), a `@Volatile`
abort-requested flag mirrors the signal, because cancellation is structurally
invisible inside `NonCancellable`. Break out of a `Flow` collect with
truncation operators (`transformWhile`/`takeWhile`) when the break is a
per-element predicate, else a private sentinel exception caught immediately
outside the collect (kotlinx's own operators do this internally); sentinels
never cross a public API boundary or survive a generic catch. Timeouts use
`withTimeoutOrNull` — or a `TimeoutCancellationException` catch wrapping only
the `withTimeout` call — with real failures propagating from outside the
block, and plain `CancellationException` always rethrown. `NonCancellable` is
reserved for must-complete tails (terminal events, resource release) and used
alone in the context. Event delivery uses one awaited suspend sink plus a
suspending-emit `SharedFlow` for observers — never `tryEmit` where loss is
unacceptable. Serialization picks per call path: `Mutex` when the section
suspends, plain locks or `@Volatile` snapshots when it does not.

Time and deadlines: domain code injects `kotlin.time.Clock` (the
`Date.now()` analog); direct wall-time reads exist only in the helpers whose
job is to stamp wall time (uuidv7, synthetic tool-result stamps, diagnostics),
and each cites this rule. The shared OkHttp client carries the 300 s inter-read
idle cap (undici `bodyTimeout` analog) with
per-request header-phase deadlines (provider-SDK fetch-timeout analog);
OAuth HTTP uses whole-exchange call deadlines (the `AbortSignal.timeout`
analog).

The generated model catalog includes only providers supported end to end and
must not be hand-edited.

## Architecture

- Ported runtime code lives under `packages/`, in Gradle modules mirroring pi's
  `packages/ai`, `packages/agent`, `packages/coding-agent`, and
  `packages/telemetry`. Keep those modules platform-neutral.
- The Android application lives under `app/` and owns presentation, lifecycle,
  navigation, input, settings, credentials, platform adapters, and app-specific
  tools. It projects runtime state rather than duplicating it.
- Use single-activity Compose with MVVM/UDF, immutable `StateFlow` UI state, and
  state-hoisted composables.
- `PathfinderApplication` is the manual composition root. Add a DI framework
  only if the dependency graph clearly justifies it.

### Framework ownership

Pathfinder decides what to show and what actions mean. Prefer letting Android,
Compose, Material 3, and the libraries we adopt handle how they work.

- Choose the standard component that matches the interaction before assembling
  one from lower-level primitives. Prefer its default appearance, sizing,
  typography, spacing, accessibility, and interaction feedback.
- Let the framework manage navigation transitions, back gestures, lifecycle,
  and state restoration. Avoid coordinating the same behavior in app code.
- Use library APIs for state and processing lifecycles rather than reproducing
  them in the application.
- Deviate for concrete application requirements. Keep exceptions narrow and
  explain non-obvious reasons.
- Consult current official Android documentation, implementation, and samples.
  Local source checkouts under `~/Projects/` may be ahead of the dependencies
  we ship; verify behavior against the shipped versions.

## Error handling

Validate external input. Trust internal contracts; don't add defensive guards
or silent fallbacks for states that should be impossible.

Let failures propagate. Catch only for specific recovery, required cleanup,
or translation at an established error boundary. Preserve the cause without
exposing sensitive data. Don't turn programming errors into ordinary user errors.

## Security

Never log API keys, credentials, message text, model responses, or tool
arguments and results. Secret form values remain ephemeral, secret-bearing
types must redact their string representations, and persisted credentials stay
behind the Android Keystore-backed boundary.

## Logging

`packages/` stays quiet like pi: failures surface through typed errors and
flows, and the app layer logs them. App code logs through slf4j only; debug
builds bind it to `android.util.Log` with a tag per class, logging info and
above; release builds log warn and above. Lifecycle transitions log at info, recoverable
degradation at warn, surfaced failures at error. Never log credentials,
message text, model responses, or tool arguments and results.

## Release

Bump `versionCode` and `versionName` in `app/build.gradle.kts` in a dedicated
`Release vX.Y.Z` commit on main, then tag that commit `vX.Y.Z` and publish a
GitHub release for it. Publishing triggers `.github/workflows/release.yml`,
which builds and signs the APK from the tag and uploads it to the release.
The tag must point at the bump commit: the workflow builds from the tag, so
an unbumped tag ships an APK whose versionCode does not advance and
Obtainium installs fail.

Once the GitHub release is published, report it as published without waiting
for the workflow to finish. The signed APK may not be available yet.

Create and publish test pre-releases only when explicitly requested. Test
builds ship the same way, tagged `vX.Y.Z-beta.N` with `versionName`
`X.Y.Z-beta.N` and marked as a pre-release on GitHub; tag and versionName
match exactly, since Obtainium compares the tag against the APK's
`versionName`. Promotion is a fresh `X.Y.Z` bump and `vX.Y.Z` release, never
un-flagging the beta tag.

## Check

Test observable behavior through public interfaces. Fake external dependencies
at their boundaries. Trust libraries to test their documented behavior; test
what Pathfinder decides, not private helpers or incidental call order. The
Kotlin port is our implementation, so verify its behavior against pi.

Do not start Android emulators. Interactive testing normally uses a
pre-release installed on a physical device.

```bash
./gradlew spotlessCheck test assembleDebug
```
