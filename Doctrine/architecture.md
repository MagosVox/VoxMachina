# Architecture — Vox Machina v2.0

**Law tier:** Open to amendment, except clauses marked Foundational

## Signal Domains (5) (Foundational)

### Float32 (FLAC / FFmpeg / DSD→PCM) (Foundational)
```
Source → Decoder → BufferedSourcePipeline (producer -18, ring buffer)
  → SwappablePcmSource
  → HotSwappableResamplerSource (bypass when source rate == spec rate;
      active NativeResamplingPcmSource (the resampler cascade) when rates differ — reconfigured at
      T14 (a cut: the outgoing look-ahead is discarded) and at the gapless drain-swap (the outgoing
      kernel is retired and its look-ahead drained into the join))
  → [Tempered stage — first in the float chain; identity at slider 0 or an identity resolution, arch.DSP.1(d)]
  → [HeadroomApplier — dynamic: present when !bitPerfect (session-captured) && EQ absent]
  → [EQ — hot-swap] → [Convolver — hot-swap]
  → FloatPayloadAssembler → PcmPacker → USB
```
- No `GainSource` stands in the chain: `audio/source/GainSource.kt` (the ducking wrapper) is constructed nowhere.
- **The float32 word is the HAND-OFF, not the interior**. Every stage receives and emits interleaved float32. The resampler (the Furnace), the EQ (graphic and parametric) and the Convolver compute inside in float64, and a float rounding happens only at a stage's exit. Their designs are made wider still and rounded once: the EQ's biquad coefficients, and the spectra of the graphic FIR and the room IR, are formed in double-double. The domain's name stays "Float32": it names the word on the wire between stages. Mechanisms: arch.DSP.1(c).
- Seek: async fire-and-forget via `requestSeek()` on pipeline
- Source→output domain conversion lives at the commit layer (drain-swap +
  engine seek handler), using the ratio
  `capturedSourceRateHz / capturedOutputRateHz`. Under identity conversion
  (source rate == spec rate) the ratio is 1 and the conversion is
  exact identity.
- DSD→PCM variant: DsdByteSource → DsdToPcmSource → BufferedDsdPcmPipeline (producer -18)
  - **Two-stage fallback (Sovereign Reach):**
    - Stage 1 — Decimation: `RegimeClassifier.selectDsdIntermediateRateHz(dsdRate)` returns
      the highest byte-aligned 44.1 kHz-family rate the sovereign decimator can produce for
      the given DSD source rate. Pure function of source rate; DAC-independent. DSD64 is
      capped at 352.8 kHz (ratio 8) due to the byte-step constraint (`ratio >= 8 && ratio % 8 == 0`).
      DSD128 and above yield 705.6 kHz intermediate.
      - **Construction:** the Sovereign Decimator is one native core with one plan
        per ratio of DSD bits per output frame (8, 16, 32, 64, 128; 2, 2, 3, 3 and 4 stages). Stage 1 is a FIR read through byte
        lookup tables on the 1-bit stream, producing multibit samples; stages 2 and later are multibit FIRs, the last a 2:1 stage,
        sharp, taking in twice the output rate. Every stage is odd-length linear phase, so the group delay is a whole number of
        source bits (`delayBits`). The leading `leadingTrimFrames` output frames are discarded so that an impulse at source bit n0
        peaks at output frame n0/ratio, to within the declared residual `alignResidualFrames` (|r| ≤ 0.5 frame); the trim is
        re-armed at construction and on every seek. At end of stream the tail is flushed over as many calls as it takes,
        seed-padded, before the source reports exhaustion, so the last source sample is delivered. The plans are generated
        constants (`dsd_decimator_plans.generated.h`, rendered from a frozen record); nothing is designed at runtime.
      - **Same-format gapless join, engine lane only (the heretical twin trims
        and flushes and joins no DSD stream; where that lane converts both tracks to PCM on a joining route, they join as
        PCM, each through its own decimator):** for a successor of the same DSD rate and channel count, the outgoing track’s producer
        HOLDs at the end of its bytes instead of flushing. The incoming track’s primed byte reader (`DsdContinuationTicket`)
        crosses beneath the one decimator (`SwappableDsdByteSource`); the decimator is not reset, flushed or re-trimmed, and a ring
        marker ends the outgoing track at exactly N_A frames, N_A being the frames delivered plus the trim. If the incoming bytes
        fail, the stream ends at N_A, the tail flushed up to it. When no successor comes, the HOLD ends by a verdict derived live,
        never latched by an end-of-track event: the queue coordinator issues it when the outgoing reservoir has drained to
        `HOLD_END_FLOOR_MS` with no continuation staged, and the paced session’s empty-reservoir check is the backstop; both go
        through `declareEndIfAwaiting`, which yields to any continuation already staged (the check and the declaration are one
        step under the host’s lock). A legacy swap over the live decimator (`declareNoSuccessor`) and a seek inside the window
        (`vetoForSeek`) also end the HOLD, but yield to no ticket: each cancels an uncrossed staged ticket, and a crossed one is
        past recall. The outgoing track then plays whole, its tail flushed, and the stream ends.
    - Stage 2 — resample: `RegimeClassifier.selectPcmFallbackRateHz(dsdRate, profiles)`
      returns the DAC's highest advertised rate across ALL families, with a short-circuit that
      returns the intermediate rate directly when the DAC natively advertises it. This rate becomes
      `ctx.spec.sampleRateHz` via the classifier. The float session builder wraps the swappable-wrapped
      decimator pipeline in the session's one permanent `HotSwappableResamplerSource`: ACTIVE (a `NativeResamplingPcmSource`, the resampler cascade — it bridges
      intermediate → DAC output rate) when intermediate ≠ spec, a bypass when equal. Structurally
      identical to how a rate-mismatched FLAC session is handled (the same wrapper, no DSD-specific
      code). The wrapper reports the spec rate, so admission sees no mismatch and no second resampler
      is inserted.
  - When intermediate == spec (44.1 kHz-family-complete DACs, e.g. TC44Grip): the wrapper is a
    bypass, with no resampling. Pipeline card renders only DECIMATION row.
  - When intermediate ≠ spec (48 kHz-family-dominant DACs, or any DAC that doesn't natively
    advertise the decimator's byte-aligned rate): pipeline card renders DECIMATION + RESAMPLE rows.
  - Resulting topology (Sovereign Reach engaged):
    ```
    DsdToPcmSource (intermediate rate) → BufferedDsdPcmPipeline (ring buffer, format=intermediate)
      → SwappablePcmSource → HotSwappableResamplerSource (active: NativeResamplingPcmSource,
        intermediate → output; bypass when equal)
      → Session (reads at ctx.spec.sampleRateHz = DAC output rate)
    ```
  - Seek: domain conversion applied — output-domain `trackRelative` multiplied by
    `capturedSourceRateHz / capturedOutputRateHz` before calling `pipeline.requestSeek()`.
    Seek alignment delta: ≤11.6ms (DSD64) to ≤1.45ms (DSD512).
  - Drain-swap commit: `DsdPcmFloatPayload.targetFrames` is in intermediate domain; commit
    path converts to output domain via `targetFrames * outputRateHz / sourceRateHz`, matching
    the `FloatPayload` branch pattern.

### Integer Passthrough (Foundational)
```
Source → Decoder → BufferedByteSourcePipeline (producer -18, ring buffer)
  → SwappableByteSource → BytePassthroughFormatter → Reservoir
  → [ApplyGain when DVC engaged] → USB
```
- DVC OFF: no float conversion, no arithmetic. Bytes on disk = bytes on wire.
- DVC ON: existing post-reservoir Living Gain `ApplyGain`
  multiplies + truncates in the integer domain. Same gain stage that serves
  float-derived integer reservoir output. Fidelity tier: LOSSLESS_PROCESSING_ATT.

  **Effective gain = lever pair × normalization factor:**
  DVC, ducking and balance are composed in Kotlin into the live lever pair; the DIGITAL
  normalization factor is a separate native scalar (`g_norm_live`), staged per track on
  the §SC11 boundary marker's written-byte cursor and **promoted at assembly, byte-exact,
  at the boundary byte** from a drain-side pending FIFO (`ApplyGainAcrossPendingNorm`
  splits the chunk at the threshold). The unity bypass tests the effective product.

  **The one entry ahead of the cursor:** the single
  exception to staging on the written-byte cursor. At most one pending entry sits ahead of
  the written cursor, and it is the newest: B's entry moved to a Wide crossfade's edge, or the
  skip's unplaced entry (`LLONG_MAX`). Only the pacing thread moves it, by whole frames from
  the cursor, before any byte at its threshold is written. The split loop promotes it only at
  its threshold and never the sentinel; UPDATE_PENDING writes into it; a flush promotes it; a
  reset drops it; a stage behind it first moves it to the cursor; a skip withdrawal pops it and
  clamps its copy there. The one `moved` bit steers the withdrawal's copy length and nothing
  else; no further entry attribute may drive the copy without its own amendment.

  **The normalization ceiling:** the factor
  travels with its ceiling as ONE unit: one pending FIFO entry, and one packed lock-free
  64-bit atomic live (`g_norm_live`); no chunk sees a factor with another's ceiling.
  `ApplyGain` forms `norm_eff = min(factor, ceiling × duck / max(gL, gR))`, and when the
  bound engages the louder channel's gain is exactly `ceiling × duck` (the other keeps
  the lever ratio). The ceiling is per track and signal-independent (`10^(−TP/20)` for a
  boost with a valid true peak, 1.0 for a boost without one, the `FLT_MAX` sentinel for a
  cut, ReplayGain, SafeDuck or none, which skips the bound bit-exactly); it is therefore
  not a limiter under arch.DSP.1(d)(vi). The divisor is the listener's lever (DVC ×
  balance): the audio-focus duck is a separate native scale (`g_duck_scale`) applied in
  full after the bound and never returned by it. A corrupt ceiling sanitizes to 1.0, never
  to the sentinel. Resets restore (1.0, sentinel) and duck 1.0. **Precedent:** this is the
  one bound folded inside `ApplyGain`; no further bound is folded there without its own
  amendment. This is
  a named mid-session live-apply under arch.DSP.1; the reap-time marker pop (Kotlin §TR6(b)
  event) is untouched. Diagnostics report the effective product (lever × the bounded
  factor, formed by the same function as `ApplyGain`) at ASSEMBLY time (leads the
  audible byte by the in-flight depth).

  **The HARDWARE realization of the audible-boundary rule:** under the HARDWARE sink the normalization is the DAC Feature Unit's
  SET_CUR offset, and every HVC dispatch, for every reason (track change, rocker, slider,
  toggle, attach, resume, late correction), reads it inside `hvcDispatchMutex` from the
  heard state, `GainController.displayed` (`heardHardwareNormalizationDb`, the HARDWARE
  arm of `appliedOf` at the dispatch's own setpoint and range). That state is published
  at each boundary (natural, T14 cut, generation-stale) before the boundary's dispatch
  (on a skip fade, the T14 cut's state is seeded in the cut, before the ack),
  frozen inside a pending window (so a normalization-source flip made inside one reaches
  the DAC at that boundary: up to ~8 s on a network track, and held until resume if
  paused inside the window), and equal to live outside one; the sink gate stays live.
  While a Passage's crossfade edge is pending under HARDWARE, the heard state is the outgoing
  track's state held on the edge queue's front entry (on a skip, entries at or behind the cut stay in front and the skip's entry carries the first beyond-cut state): still a state
  resolved at each dispatch's own setpoint and range, never a held dB; heard
  equals live outside a window or a hold. A late measurement of the outgoing track during a
  hold is lost, as a stacked late correction is.
  The leading level (`normalizationGainDbForHvc`, the committed track's) is read
  only by the commit-time capture (the Passage reads the live state through the quantized
  level function) and is never sent to the DAC.
  The rule is deterministic in WHICH track's level is sent, not in WHEN it is sent. Its
  declared limits (the withdrawn arm, cancel or seek after the seed, generation-stale with
  another boundary pending, the skip-fade tail, rollback, a sink toggle inside a window,
  a stacked late correction, the writer check-then-write at cold start and T14) are
  declared here.
- Seek: async fire-and-forget

### DSD Native (TYPE_I_RAW_DATA) (Foundational)
```
DSF/DFF → DsdByteSource → SwappableDsdByteSource
  → BufferedDsdByteSourcePipeline (producer -18, ring buffer)
  → BufferedDsdByteReader → DsdNativePayloadAssembler → USB
```
- Bit reversal via DsdBitUtils LUT (DSF = LSB_FIRST → reversed)
- Stream byte order (0..N), no kernel swap
- Silence: 0x69 (MSB) or bit-reversed equivalent
- Seek: synchronous latch-based via `seekTo()` on pipeline

### DSD DoP (DSD over PCM) (Foundational)
```
DSF/DFF → DsdByteSource → SwappableDsdByteSource
  → BufferedDsdByteSourcePipeline (producer -18, ring buffer)
  → BufferedDsdByteReader → DopPayloadAssembler → DopPacker → USB
```
- DoP markers: 0x05/0xFA alternating per frame
- Marker state resets on seek (aligned to frame parity)
- Seek: synchronous latch-based

## Core Components

### PlaybackEngine
- Owns coordinator/session/queue/USB state. Lives in PlaybackService. Charter §I.6, Law F1.
- `PlaybackEngine` is a thin owner that
  wires extracted managers and exposes the public coordinator/queue/diagnostics API.
  Domain logic lives in dedicated collaborators:
  - [`PlaybackCoordinator`](#playbackcoordinator) — device/connection/session lifecycle state machine
  - [`SessionCreationDispatcher`](#sessioncreationdispatcher) — session-creation builders and DSD spec override
  - [`SessionLifecycleManager`](#sessionlifecyclemanager) — session-completion + rate-switch handling
  - [`DspChainManager`](#dspchainmanager) — EQ / Convolver / Crossfeed / Auditory-Comp hot-swap
  - [`ClassificationTruthManager`](#classificationtruthmanager) — `ClassificationInputSnapshot` cache + reactive flow
  - [`OutputPathController`](#outputpathcontroller) — pure derivation of [`OutputPathState`] from `CoordinatorSnapshot`
  - [`OneFilePlaybackOrchestrator`](#workflow-layer-onefileplaybackorchestrator) — source-preparation workflow
  - `GainController`, `UsbConnectionManager`, `QueueEventBridge`, `PlaybackQueueCoordinator`,
    `PrewarmController`
- Session pipeline fields (`activeSession`, `activeSessionSpec`, pending payload slots,
  swappable references) remain in `PlaybackEngine` and are read by
  `SessionCreationDispatcher` through getter lambdas. The prewarm slot
  `activePrewarmedPayload` lives in `QueueEventBridge` as an `AtomicReference` with ONE owner:
  every queue-side writer swaps (`getAndSet`), and the dispatcher's sole access is
  `claimPrewarmPayload()` = `getAndSet(null)`.

### PacedStreamingSession
- Pacing loop at THREAD_PRIORITY_URGENT_AUDIO (-19)
- Domain-aware: FLOAT32, INTEGER_PASSTHROUGH, DOP, DSD_NATIVE, DSD_MODULATED
- Pause (T13 silence), seek (F11), stop. Silent pre-roll.
- Strategy: INLINE or RESERVOIR
- Assembler pattern: Float, Integer, Dop, DsdNative payload assemblers

### Buffered Pipelines (4)
| Pipeline | Domain | Buffer | Seek | Producer Priority |
|----------|--------|--------|------|-------------------|
| BufferedSourcePipeline | Float (FLAC/FFmpeg) | PcmFloatBuffer | Async | -18 |
| BufferedByteSourcePipeline | Integer bypass | PcmByteBuffer | Async | -18 |
| BufferedDsdByteSourcePipeline | DSD Native/DoP | PcmByteBuffer | Sync (latch) | -18 |
| BufferedDsdPcmPipeline | DSD→PCM decimator | PcmFloatBuffer | Async | -18 |

All governed by BUFFER_INGRESS_CHARTER.md (B1-B12).

### SessionFactory
- Pure builder helpers invoked by [`SessionCreationDispatcher`](#sessioncreationdispatcher).
  Creates float, integer, DoP, DSD Native sessions; assembles `RenderTruth`, `TransportConfig`.
- Composes `StructuralTruth` + `DynamicTruthSnapshot` into `ClassificationInputSnapshot`
  for the fidelity computer (Constitutional Amendment).
- Budget params, admission evaluation.

### SessionCreationDispatcher
- Owns the session-creation lifecycle extracted from `PlaybackEngine`. Houses the domain-routing dispatcher `executeCreateSession`,
  which creates ONE
  `Launch(epoch, guard, terminal, claimedPayload)` per coordinator `CreateSession(epoch)`
  under `installLock`, then routes by domain to four PURE builders that perform NO shared
  write and return a typed `SessionBuild`:
  - `buildFloat` (float + DSD→PCM)
  - `buildDop` (DoP)
  - `buildNative` (DSD Native)
  - `buildInteger` (integer bypass) → sealed `IntegerOutcome { Built, Superseded, NotPossible }`
    dispatched by an explicit `when` (a superseded integer build never falls through to float)
- ONE installer `installBuild(ctx, build)` is the sole shared-write site: five sections —
  1 locked consult; 2 unlocked release/forget of the claimed prewarm payload (the 500 ms join);
  3 locked consult → clear the previous domain union → publish `build.domain` → bind seek →
  `adoptSession` (no dispatch); 4 unlocked `SessionCreated` dispatch; 5 locked consult →
  resampler config, seeds, `pendingDsdPcmPipeline`. A superseded build is dropped on its
  locals (`build.abort()`, `dropSupersededBuild`) outside the lock.
- ONE terminal per launch: `publishTerminal` (CAS gate on `Launch.terminal`; clears the start
  mark; the single raw `SessionTerminated` dispatch; never under `installLock`). `failLaunch`
  classifies a fault after the guard's cancel as CANCELLED (`Log.w`, no toast) else ERROR.
  The pacing loop's `finally` publishes through the launch's gate captured at
  `executeStartSession`; `executeStopSession` cancels the creation job BEFORE stopping the
  session and dispatches no coordinator terminal of its own. The coordinator holds a
  `StartRequested` that arrives in STOPPING and re-issues it from the terminal (the tap is
  never lost); `SessionCreated` is accepted only in STARTING.
  Three consequences are canon: (i) a held request
  has no exit but a terminal — every path that ends a launch owes the FSM exactly one, or
  the tap becomes silence with no message; (ii) accepting `SessionCreated` only in STARTING
  forecloses building a second session beside a running one — gapless is the drain-swap
  inside one session (T14), a ratified decision; (iii) who cleans an adopted session is a
  CLAIM, not an inference: `SessionLifecycleManager.startOwner` is reset at adoption
  (section 3), claimed first by `executeStartSession` (the pacing loop's `finally` then owns
  cleanup and terminal; a start that throws before the loop is launched cleans its own
  adoption under that claim, emits its own ERROR completion event and keeps the claim)
  or by the stop/invalidate no-owner branch (a never-started session;
  both callers claim by the same CAS, no `trialJob` or cleanup-flag proxy survives),
  and installer section 5 decides from that owner — seeds; decimator-only for a
  started-then-stopped launch (no terminal of its own); or drop + CANCELLED regardless of
  the guard for a launch whose `SessionCreated` the FSM dropped.
- Houses pure classification helpers: `classifyDsdRegime`, `maybeOverrideDsdSpecForDsp`,
  `buildDsdPcmFallbackRegime`. The `maybeOverrideDsdSpecForDsp` helper runs at two points of a session
  build: before launch, as the early DSD-override decision, and under `ClassificationTruthManager.lock`
  (`classificationInputLock`), as Guardrail 2's in-lock revalidation (the room's intent, part 4, under
  [`DspChainManager`](#dspchainmanager)); when
  the classifier picks DSD Native or DoP but live DSP state (DVC, the room's convolver, EQ, crossfeed, auditory comp,
  a resolvable tempered stage) forbids that route, the helper rewrites the spec to the PCM fallback rate; when no
  PCM fallback can be named it refuses (`DspOverrideResult.Refused`, carrying the classifier's typed reason) and
  the early call rejects the track. Integer PCM sources
  are not subject to this path (integer bypass + DVC is lawful via post-reservoir `ApplyGain`).
- **Single-flight invariant:** `sessionCreationJob` is cancelled and joined
  before launching a new creation coroutine, preventing concurrent `nativeOpenIsoOutput`
  calls on the singleton native transport. The cancel and the launch decision take
  `installLock`, so a cancel that returns guarantees the predecessor either published fully
  or never will; the latch is a tripwire (`Log.w`) gated on the prior launch's terminal.

### SessionLifecycleManager
- Owns session-completion handling, rate-switch outcomes, and the trial-job seam that
  bridges `OneFilePlaybackOrchestrator` results into engine session state. `SLM` reads the orchestrator
  via the engine's `@Volatile orchestrator` field — torn-read protection on rapid skip.

### PlaybackCoordinator
- Pure event-driven state machine governing device and session lifecycle. No Android
  framework dependencies — receives `CoordinatorEvent`, returns `List<CoordinatorCommand>`
  for the adapter layer to execute. JVM-testable (Charter §I.6).
- State axes: `HardwareState`, `ConnectionState`, `ProfileState`, `CoordinatorSessionState`.
  Tracks errors as an inbox; `onErrorsChanged` fires synchronously after every mutation
  so the engine's snapshot publish path observes error changes even when they originate
  outside the `onEvent` path (Anti-Pattern VI.1 prevention — silent fallback).
- Threading (diag.Th1 / diag.Th3 / tc.Th5): all public methods `@Synchronized`. JVM
  monitor reentrancy lets the adapter's `onErrorsChanged` re-enter `snapshot()` safely.

### Workflow Layer — OneFilePlaybackOrchestrator
- Source-preparation workflow extracted alongside (not above) `PlaybackCoordinator`.
  Pure Kotlin — Android-dependent operations (format probe, duration extraction,
  pipeline construction) route through a `PlaybackSourceResolver` interface (production
  binding: `AndroidPlaybackSourceResolver`).
- Sealed `PreparedPipeline` (Flac / Ffmpeg) gives a single `close()` disposal path.
- Exposes `buildPipeline` to the engine; `SessionLifecycleManager` consumes the
  `OneFilePlaybackResult` and folds it into session state. The orchestrator does NOT
  command playback start — `PlaybackCoordinator.isStartLawful` + `StartRequested` decide.

### OutputPathController
- Pure state machine that derives `OutputPathState` (`IDLE`, `PERMISSION_PENDING`,
  `TRANSITIONING`, `USB_DAC`) from `CoordinatorSnapshot`. Consumes coordinator snapshots
  as input — does NOT duplicate event handling (F4). JVM-testable (Charter §I.6).
- `TRANSITIONING` is time-bounded with a 2-second default timeout (F12); on timeout
  the controller falls back to `IDLE`. The controller tracks state only; it does not
  write silence or steer the transport — T13 enforcement during output-path switching
  is the engine's concern.

### ClassificationTruthManager
- Caches `activeClassificationInput: ClassificationInputSnapshot?` as a `@Volatile`
  field and mirrors it through a `StateFlow` so structural and dynamic truth are read
  from a single source. All mutations go through `setActiveClassificationInput` under
  the manager's own `lock` (this IS the `classificationInputLock` cited elsewhere in
  doctrine).
- `mutateDynamicTruth(transform)` — the single producer-complete setter used by
  `setDigitalVolumeDb`, `setChannelBalanceDb`, `setResamplerFilterMode`, so every user-driven
  `DynamicTruth` field is published atomically under `classificationInputLock`. It bumps the version
  monotonically and emits a single new snapshot, eliminating per-field-write torn reads.
- `recomputeLiveFidelity(resamplerActive)` — invoked after every DSP hot-swap and after
  T14 commits. Reads the cached snapshot, delegates DSP-chain rebuild to
  `DspChainManager.recomputeLiveFidelity`, writes the new snapshot, and updates
  `EngineDiagnosticsPublisher.updateRenderFidelity`.

### DspChainManager
- Owns the full DSP processor surface extracted from `PlaybackEngine`: EQ, Convolver, Crossfeed, Auditory Compensation. Field ownership
  for all four `(configuration, activeProcessor)` pairs lives here.
- Per-stage hot-swap locks: `convolverHotSwapLock`, `crossfeedHotSwapLock`,
  `auditoryCompHotSwapLock`. Audio thread reads `@Volatile` processor fields directly
  without acquiring any lock. `onDspStateChanged` callback MUST be invoked AFTER
  releasing the per-stage lock (reentrancy ban) — it is wired to the engine's
  `ClassificationTruthManager.recomputeLiveFidelity`, and entering it under a hot-swap
  lock inverts ordering against `classificationInputLock`.
- IR re-resample (IR auto-resample): `applyConvolverHotSwap` calls `reresampleIrIfNeeded`
  which delegates to [`IrResampleDispatcher`](#ir-resample-dispatcher). IR auto-resample session-rate-mismatch handling re-resamples the retained `rawSamples` through the resampler's minimum-phase ([`IrResampleDispatcher`](#ir-resample-dispatcher)) before construction; resample-failure or hot-construct-failure fires `onStructuralConfigStale` (HC1 fail-safe, Constitutional Amendment) to force a clean rebuild at the next track boundary.
- `roomIrFlow`: the IR of the room that plays, derived and never latched as `activeConvolverProcessor?.committedIrFacts?.ir ?: loadedConvolverIr`, mirrored by the ViewModel for the DSP screen's box, chart and badges. It is set only by the private `republishRoomIr()` (inside its own leaf lock), called from the custom setters of `loadedConvolverIr` and `activeConvolverProcessor` and right after a successful `commitFlip`; it does not mean "an IR is wanted" (a cleared IR with a room still fading leaves it non-null; `loadedConvolverIr` is the wanted IR); the leaf lock is taken under `convolverHotSwapLock` or `installLock` (or under none), and nothing is acquired under it.
- **The room's intent.** The room's desired state is held in ONE place, the engine's `convolverConfiguration` (master enable, IR URI, IR name) with `loadedConvolverIr` (the wanted IR at its last fit).
  1. **Writers.** Both setters are private. They are written only by three DELTA acts applied under `convolverHotSwapLock` to the engine's current intent (`setRoomEnabled`, `loadRoom`, `clearRoom`; each one engine call) and by the cold seed (`seedDspSettings`, first wins), and by the startup restore's `restoreRoom` (only while its one `roomRestorePending` flag is set), and by the re-fit write-back of `reresampleIrIfNeeded` (which preserves `rawSamples`, the IR's identity). `setRoomEnabled`, `loadRoom`, `clearRoom` and the cold seed (`seedDspSettings`) each write the engine's intent and route through the reconcile (`applyConvolverHotSwap`) under `convolverHotSwapLock`; the startup restore's `restoreRoom` writes the IR under the same lock WITHOUT a reconcile, since it commits only before any session exists (a session start abandons a pending restore), so the first session builds the room it holds.
  2. **Publication.** The configuration is published as `roomIntentFlow` inside that lock through a leaf lock, as `roomIrFlow` is; the flow carries the configuration only, never the IR. The ViewModel's configuration is a one-writer mirror of that flow (a collector on `Dispatchers.Main`), the store is read in `PlaybackService.onCreate` to seed the engine and is then a write-behind sink of the ViewModel's mirror.
  3. **The reconcile.** `applyConvolverHotSwap` is the one idempotent RECONCILE of that intent against what is built, with nothing recorded of what was built: "built matches" is read from the live processor (the committed kernel's `rawSamples` identity and rate, not busy), "failed matches" from the one failure record (`RoomBuildFailure` is the rate and the reason; the failed IR's `rawSamples` identity is held privately in `DspChainManager` beside it, written and cleared at the same sites under the same lock, and never published); a match returns without bumping the commit generation, so a no-op never supersedes a build in flight. Each act clears the failure record when it changes its key, before the adoption backstop. The audible reservoir is drained on the user's Apply Now tap (`DspApplyOrchestrator`). The old native handle is destroyed on `Dispatchers.IO` after a 500 ms defer (belt: `ConvolverProcessor.nativeCallLock`; suspender: 500 ms defer).
  4. **What a session reads.** A session build reads the intent once for its float build (`roomIntentSnapshot`, taken in `runLaunch` right after the adoption gate rises, after the prior-job join) and threads it; the early DSD-override decision reads its own snapshot before launch; Guardrail 2's in-lock revalidation reads it live (lock-free, so it may tear between its two reads: the adoption-end reconcile is the backstop). When the last adoption ends, `endSessionAdoption` reconciles once, checking for a live session and applying inside `convolverHotSwapLock`, so a stop cannot fall between the check and the apply.
  5. **The startup restore.** The saved IR is opened again when the player starts: `PlaybackService.onCreate` settles the four saved DSP settings (EQ, room, crossfeed, auditory compensation) into the engine through `seedDspSettings` before any session can exist, then launches the room's startup restore off Main through the one decode body the picker also uses (`readAndDecode`). While it runs it is pending, one flag under `convolverHotSwapLock`; the first act to arrive (its commit or failure, an abandon, a pick or a Clear) ends it, and every later act does nothing. No session ever waits for it: every session start on either lane (the USB lane in `executeCreateSession` once past its entry guards and before the early DSD-override snapshot, so a launch that halts without playing leaves it; the heretical lane in `create` just before it reads the room) first abandons a restore still pending, which states "not opened in time" on the card and leaves the room off until it is picked again. A commit therefore lands only before any session exists, so the room never switches on mid-song and the early DSD-override snapshot and Guardrail 2 always read the same room. A pick or Clear always outranks it.
  6. **The card.** The ViewModel mirrors and writes; opening the app applies nothing to the audio. A file that cannot be opened, or that was not opened in time, is stated on the card in one sentence naming it while the store keeps its URI and name; the card derives it (the picker's own error, else the engine's restore failure), latching nothing.
- `recomputeLiveFidelity` rebuilds the in-chain DSP stage list reactively in response
  to EQ / Convolver / Crossfeed / Auditory-Comp transitions plus T14 (which toggles
  `RESAMPLER_IRON_FURNACE` chain membership via `isResamplerActive`) and per-chunk
  HeadroomApplier derivation. The result is folded into a fresh `StructuralTruth.dspChain`
  and published as part of the next `ClassificationInputSnapshot`.

### IR Resample Dispatcher
- `IrResampleDispatcher` interface + `NativeIrResampleDispatcher` production binding.
  Resamples an IR from its loaded sample rate to the session's spec rate at IR-load
  time. Pure init-time use — never called from the audio thread.
- Production uses the resampler cascade in `MINIMUM_PHASE` mode — the minimum-phase transforms of
  the cascade's stages, the SAME kernel that plays music (no second IR kernel exists): linear-phase
  resamplers (Mathematical / Brickwall) introduce pre-ringing on transients, which is
  exactly the worst-case input for an IR (sharp leading transient). Apodizing would
  also be acceptable; Mathematical / Brickwall would not. The IR path is excluded from the fidelity
  floor of the playback conversions (IR path excluded): it keeps minimum phase and is
  held to the stopband, alias and THD+N cells only. The cascade's DC response is unity, so a resampled
  IR's tap sum scales by the rate ratio.
- One-shot per call, the IR's LEADING portion in one call: the yield is capped at what the convolver
  accepts (the room's ceiling at the session's rate, `ceiling(rate)`) plus the kernel's tail — the dispatcher reads the minimum-phase
  description (its block latency and span) and feeds min(n, ceil(ceiling · Q / P) + span + block latency)
  frames, so every output frame below the ceiling is bit-identical to the whole-IR resample's (the
  overlap-save block's rounding is the term that reaches back; the span is margin); the loader refuses a file over
  262,144 frames (`MAX_FILE_FRAMES`) and otherwise truncates to the ceiling. The refusal is by frames, so its length in time
  follows the file's own rate (5.94 s at 44.1 kHz, 1.37 s at 192 kHz, 0.68 s at 384 kHz); its sentence states the file's
  frames and time at its rate beside the limit's, and a file over the 16 MiB byte bound is refused by a sentence of its own that also names the frame limit (any file
  past that bound is past it). The ceiling is anchored at 768 kHz:
  `ceiling(rate) = min(131,072, ⌊65,536 × 768,000 / rate⌋)`, so no rate costs more per chunk than 768 kHz at 65,536 taps
  (131,072 up to 384 kHz; 71,331 at 705.6 kHz; 65,536 at 768 kHz). It is one function per lane, read by every cut site; the room
  has its own native limit (`kConvolverMaxRoomTaps`) and entries (`convolver_create_room`, FDL sized to its own kernel), while
  the EQ keeps `kMaxIrTaps` (65,536) bit for bit. The cut is stated: where the kept kernel is shorter than
  the file at the session's rate, the CONVOLUTION stage, the DSP screen and the export say so. Create handle (a pair beyond
  the memory ceiling is refused at create, and the caller treats it as the failed resample the re-resample
  failure path — HC1 — already routes); allocate output room for the fed frames' yield plus the cascade's
  ring slack (the cascade queues what the room withholds and refuses, counting it in `droppedFrames`, input
  beyond its ring slack — so the room must cover the call's yield); process; flush the finite tail;
  destroy. The interface exists so `ConvolverIrLoader` can be unit-tested with a fake
  implementation that doesn't require the native resampler library.

### RegimeClassifier
- 4-policy classify (WIDE / SOURCE_MATCHING / BIT_PERFECT / MODULATED_DSD)
- Lossless allowlist gate, codecClass parameter
- **Pure function of structural inputs only:**
  `RegimeClassifier.classify()` accepts `(profiles, requestedSampleRateHz, requestedChannelCount,
  policy, quirkProfile, sourceFormat, codecClass, dacDsdProfile, dsdOverride)`. No DSP-intent
  parameter (`eqActive`, `digitalVolumeActive`, `convolverActive`) is a classification input.
  The classifier does not know about live DSP state.
- **The DSP-aware DSD fallback is decided at session-build time**, by `maybeOverrideDsdSpecForDsp`
  (see [`SessionCreationDispatcher`](#sessioncreationdispatcher)).
- Contained Heresy: BIT_PERFECT + float domain → downgrades to SOURCE_MATCHING for DSD routing
- `selectPcmFallbackRateHz(dsdRate, profiles)` is the Stage 2 rule of the DSD→PCM variant (Float32,
  above). The advertised-rate candidate union spans both
  the discrete `sampleRates` set AND each profile's continuous-range bounds (`continuousRange:
  IntRange?`, the `bSamFreqType == 0` `[tLower, tUpper]` bounds preserved by `DescriptorScanner`); a UAC1 endpoint advertising a continuous range can therefore
  serve as a fallback target at its range ceiling, not merely at canonical discrete points.
  Returns null → `DSD_NO_FALLBACK_RATE` rejection when the DAC advertises no rates at all.

### DsdRegimeRouter
- BIT_PERFECT: Native only (rejects if no Native alt)
- MODULATED_DSD (the creed): Native only, `tryNative ?: Rejected(NO_NATIVE_DSD)` — no DoP, no PCM tail; multichannel DSD rejected as `MODULATED_DSD_UNDELIVERABLE`; a PCM source rides the `ModulatedPayload` / `DSD_MODULATED` session family, not this router
- SOURCE_MATCHING: Native → DoP → PcmFallback cascade; the only policy that honours the DSD transport override
- WIDE: PcmFallback at the Wide pair only — never Native, never DoP; every DSD source is converted to PCM at the one pair, and the override is inert
- `preferDopOverNative` toggle for user preference

### RegimeAdmissionFilter
- Ceiling packet geometry admission, 7 stages
- RAW_DATA alts excluded from PCM admission

### DSD Header Witness — Route by Magic, Refuse the Unrecognised (Foundational)
A source's account of its own bytes is not a fidelity witness (Charter §XI.1): the header probe
witnesses the bytes, and a DSD it cannot admit is refused with a typed reason on every lane —
never a `null` that falls through to FFmpeg, whose `dsf_probe` accepts on magic alone and would
decode the file to PCM silently.
- **Route by magic.** `parseDsdHeader` (`audio/dsd/DsdHeaderProbe.kt`): a local file's label
  (MIME / extension / displayName) remains a positive admission, but the label-positive path peeks the
  first four bytes of the SAME open (`PushbackInputStream`) and routes a mislabelled sibling
  container by its real magic (`DSD ` → DSF, `FRM8` → DFF, `wvpk` → WavPack-DSD; `SniffedKind`).
  Magic is the whole witness when labels are silent or only the generic `audio/dsd` MIME is present.
- **Provenance switch.** `trustPositiveLabels = false` is passed at ONE site — the HTTP branch of
  `QueueEventBridge.tryParseDsdHeaderSuspending` — because a server's MIME is an
  unauthenticated claim and must never suppress the sniff.
- **Typed structural reject.** `rethrowStructuralReject = true` (opt-in; the default is byte-identical, so
  Assay and Loudness are untouched) rethrows a parser refusal made after the magic was recognised as
  `DsdStructuralRejectException`. Both arms of `tryParseDsdHeaderSuspending` report it as
  `ProbeFailureReason.UnsupportedContainerVariant`.
- **Decoded-codec backstop.** `DsdCodecNames.isDsdCodec` (`audio/dsd/DsdCodecNames.kt`; `dsd_lsbf` /
  `dsd_msbf` / `_planar` ∪ `dst`) refuses a DSD that the decoder reports and the header probe did not
  recognise: the network resolver (`AndroidPlaybackSourceResolver.kt`) and its local twin
  (`probeFormat` → `DecodedDsdRefusedException` → `OneFilePlaybackOrchestrator` catch). Declared
  limit: WavPack-DSD decodes under `wavpack` and rests on the header sniff alone.
- **Heretical lane.** Dark of the queue bridge, so it has its own door: `PlaybackService.probeActiveDsdWitness`
  yields the tri-state `HereticalDsdWitness` (`Absent` / `Present` / `ContainerRefused`,
  `heretical/dsd/HereticalDsdWitness.kt`), memoized per URI; its marker exception crosses the heretical
  wall without importing engine types.
- **One readout.** Keyed on the REASON, never the URI: `QueueEventBridge.dsdRefusalErrorCode` maps every
  `UnsupportedContainerVariant` to `ErrorCode.SKIP_DSD_CONTAINER_REFUSED` (E35, `engine/ErrorCode.kt`,
  inside the fold-exempt track-rejection range E20–E39); only true network reasons keep E15. Prewarm and
  immediate-cut refuse by throwing `NetworkPipelineOpenException` so that cold start shows ONE card.

### Queue Layer
- QueueManager: linear + shuffle. addTrack, insertAfterCurrent, removeTrack.
- Commit paths: SOURCE_SWAP (drain-swap), TRANSPORT_CYCLE, COLD_START
- Drain-swap (§TR6): universal — float (SwappablePcmSource), integer (SwappableByteSource), DSD (SwappableDsdByteSource), DSD→PCM (SwappablePcmSource wrapping BufferedDsdPcmPipeline)
- PrewarmController: time-based threshold (2 s for a local or SAF next track, 8 s for an HTTP(S) one). All 5 domains prewarmed.

#### Drain-Swap Phase Discipline (§TR6)

Drain-swap commit is split into two phases:
- **Phase A (causal, `commitCallback`):** source swap `commitDrainSwap`, active URI,
  prewarm fields, session description, and the raising of the pending-transition
  ledger count — the causal state, one indivisible block. The ReplayGain re-seed's normalization STAGING,
  the `PendingTransition` push and `setBoundaryMarker` are PLACED at the audible boundary: inside this
  block when no float resampler is in the path, otherwise at the exact output index at which the incoming
  track's first frame is emitted (`HotSwappableResamplerSource.atOutgoingEnd`; see the HWSS section).
- **Phase B (display, `applyBoundaryTransition`):** `trackOffsetFrames`, `currentTrackDurationFrames`,
  `queueSessionGeneration`, `currentTrackGeneration`, scrobble, `PublishSnapshot`, `TrackTransitionEvent`,
  **source metadata** (a display-surface field: it must update at the audible boundary, not 2 s early
  when the producer commits).

`PendingTransition.displayCommands` carries Phase A's `commitDrainSwap` return commands
(`EmitTransitionEvent` + `PublishSnapshot`) to Phase B for §D2/§D3-ordered dispatch.

**T14 Obligation #0b:** After any T14 success, both `currentTrackGeneration = capturedGeneration`
AND `queueSessionGeneration = capturedGeneration` must be written as a paired operation. Omitting
the `queueSessionGeneration` write causes the SLM generation gate to fail for all subsequent
events in the session, silently suppressing `QueueEvent.SessionTerminated` and `PacingUpdate`
dispatches — queue appears dead after the next natural end.

#### Sealed Witness Integrity (§TR6(c))

- **Byte-granular straddle split:** When a reservoir watermark boundary falls inside a chunk,
  `BumpIntegrityGenerationOnly()` (native primitive, holds `g_reservoir.mutex`) atomically resets
  CRC accumulators and sets the watermark at the cumulative bytes written. Each chunk is positioned
  by the one true drain cursor, `g_cumulative_drained_bytes`, as captured inside `ReadFromReservoir`'s
  hold, so a bump or flush cannot shift any later chunk. Three cases:
  - Case A: chunk entirely below the watermark (or integrity ineligible) → skip, hash nothing
  - Case B: chunk entirely at or above the watermark → hash the whole chunk
  - Case C: chunk straddles the watermark → `hash_offset = wm - chunk_start`, `hash_bytes = actual_read - hash_offset`
  Straddle split is applied **symmetrically** to both `source_crc` and `transport_crc` accumulators —
  the byte boundary must be identical across pre-gain and post-gain accumulators.
- **T14 Obligation #0b** (see above) ensures `queueSessionGeneration` is written after T14 success.

#### §TR6(a) Dual-Layer Generation Guard

Two layers protect against stale-generation drain-swap commits, and both are doctrinally required. Two
further elements follow them: the commit-in-flight exclusion of queue edits, and the commit's hold check.
- **(i) Preventive** — in `tryCommitPending` on all three swappables (`SwappablePcmSource`,
  `SwappableByteSource`, `SwappableDsdByteSource`): generation check BEFORE `current.getAndSet`.
  On stale: close pending source, clear all pending-slot fields, invoke `onStaleGenDiscard`
  OUTSIDE `pendingLock`, return false. `prepareSwap` requires three explicit parameters:
  `expectedGeneration`, `generationFn`, `onStaleGenDiscard`.
- **(ii) Reactive** — retained in `commitCallback`: §PS3 Capture-Clear-Invoke releases the lock
  BEFORE `cb?.invoke()`, creating a narrow slow-stale window; reactive guard re-reads generation
  and dispatches `[StopSession, PublishSnapshot]` via `pendingPostCallbackCommands`.
- **The commit-in-flight exclusion.** `tryCommitPending` raises a flag inside `pendingLock` on the fresh decision
  and clears it after the callback returns; `withCommitExcluded` runs a caller block inside `pendingLock` so a queue
  edit can cancel the staged swap before the physical swap or wait for the commit. The callback still runs OUTSIDE
  `pendingLock` (§PS3); the lock order is `queueLock` then `pendingLock`.
- **The hold check.** Inside the commit's `queueLock` hold, before any queue act, the cancellation epoch and then the
  generation, both captured at the swap's dispatch (the `SwapSource` dispatch), are re-read. A commit failing either
  takes no queue act (no pointer advance, no ledger count, no audible-from flag, no void, no `StopSession`); the
  superseding command owns the pointer and the session, and the landed physical swap is not undone.

The `onStaleGenDiscard` bridge wires `session.signalDrainSwapPending()` when `inDrainPhase`, captured at dispatch
time (not callback time).

#### Re-entrancy Guard in NativeResamplingPcmSource

On a rate-changing WIDE drain-swap, `reconfigure()` can fire inside the call stack of
`NativeResamplingPcmSource.readInterleaved` via the `tryCommitPending → onSwapCommitted` callback
chain (single-thread re-entrancy, not a concurrency issue). `HWSS.readInterleaved` captures the
outgoing resampler before entering; `reconfigure()` retires it while that read is still on the stack.
The frames the in-flight upstream read returns are the INCOMING track's, at the incoming rate.

The guard does not discard. The retiring-kernel contract:
1. **Retire: drain, then close.** `reconfigure()` first DRAINS the outgoing kernel (`drainTail()`: its Kotlin
   overflow, then the native flush until it answers 0 — the kernel's look-ahead, its group delay plus block
   latency; safe re-entrantly, it touches neither I/O buffer) into the wrapper's tail queue, then closes it
   (`close()` zeroes the JNI handle). The tail is served, whole and in order, after the commit callback
   returns and before the successor's first output: the outgoing track plays out to its last sample.
2. **Strand, do not discard.** The `if (handle == 0L)` guard immediately after `upstream.readInterleaved()`
   in the inner loop STRANDS that read: the frames are kept (`strandedInput`) and the loop exits. The
   wrapper takes them (`takeStrandedInput`) and hands them to the successor kernel (`pushBackInput`), which
   processes them first, in order; where the successor is a bypass (the incoming track is at the output rate)
   they are queued behind the tail. No frame of the incoming track is consumed at the wrong rate and none is
   dropped.
3. **The boundary is placed at the exact audible output index.** The kernel's look-ahead puts the outgoing
   track's last output behind the decode cursor, so the marker, track offset and normalization staging are
   not taken at the commit: `reconfigure` (inside the committing read, before anything is replaced or reset)
   computes the output index at which the outgoing track's output ends — `readBase + max(0, ceil(inputConsumed · R / r) − delivered)`,
   exact by the cascade's totals law (after flush, n input frames yield exactly ceil(n · P / Q) output
   frames) — and `atOutgoingEnd` registers the placement there; every read is truncated at the index (the
   excess is queued at the head of the tail), and the placement runs when the stream has been returned up to
   it, so the caller's write cursor IS the incoming track's first frame.
4. **A user cut discards.** `reconfigure(rate, keepOutgoingTail = false)` (the T14 cut, Law T14(b)) discards the
   outgoing look-ahead, the queued tail and every pending boundary action; at an unchanged rate it resets the
   kept kernel exactly as a seek does. A cut has no join: only the gapless drain-swap and, for its overflow
   alone, the filter-mode toggle keep what the outgoing kernel owed.
5. **Bypass → kernel.** When the outgoing track runs in bypass and the incoming track needs a kernel, the
   committing read has already read the incoming track's first frames raw: the wrapper detects the replacement
   (`swapEpoch`), hands those frames to the new kernel as its first input and returns none of them as audio.
6. **Self-heal.** A swap staged after the kernel latched upstream end-of-stream clears its state through the
   same reset a seek uses (`resetForSeek`), whose `onReset` hook tells the wrapper to restart its counters and
   its input-history ring.

Same-rate WIDE transitions on the gapless path are unaffected: `reconfigure(44100)` when `currentInputRateHz == 44100`
hits the §I-0-4 no-op guard — no retirement, no handle zeroing; the kernel continues across the join with its
history, and the boundary index is the output the kernel still owes the outgoing track.

### DspApplyOrchestrator
- Single source of truth for the user-driven seek-flush mechanic ("Apply Now")
  shared by every DSP stage. Owns per-stage dirty StateFlows, the 30 s
  visibility timer per stage, and the seek-target math (delegates to
  `ApplyNowSeekMath`).
- Lives in `engine/dsp/`. Constructed by `PlaybackViewModel` with
  `viewModelScope` and a `seekHandler` lambda that captures the engine field
  by reference (so the seek call sees the live engine after `bind()`).
- Pure/impure split: `DspApplyDecisions` (pure object) holds blocked-reason
  precedence + button-state truth table, on the `DistressCanary`
  pattern. `DspApplyOrchestrator` (impure class) is a thin shell that wires
  the pure layer to coroutines, the engine, and per-stage StateFlows; its
  unit tests use `Dispatchers.Unconfined` (no `kotlinx-coroutines-test` dep).
- Per-stage policy (`StagePolicy`): rewindMs, displayMode (`HIDE_WHEN_BLOCKED`
  vs `GREY_WITH_REASON`), visibilityTimeoutMs, enforcedReasons set. EQ uses
  100 ms / hide / 30 s / minimal-reasons; Resampler uses 500 ms / grey-with-
  reason / 30 s / full 5-row reason inventory. The values are per stage (biquad tail vs the
  resampler cascade's look-ahead). The Resampler's 500 ms is the RESERVOIR term only: its Apply Now rewind is that term plus the new
  kernel's tail (its group delay plus block latency, from `describe`; `DspApplyOrchestrator.rewindMsFor`),
  so the rewind is never less than the new kernel's tail and covers what the toggled kernel has not yet
  produced.
- **`mutateDynamicTruth(transform)` primitive:** see [`ClassificationTruthManager`](#classificationtruthmanager).
- **`inChain` predicate for Apply Now visibility:** `PlaybackViewModel.applyEqNow()` and
  `EqScreen.kt`'s `showApply` predicate gate on `!session.isBitPerfect` rather than
  "is the stage's master-enable on?" — correctly answers "can a flush have an audible
  effect?" per `charter.D5` (Apply Now is reservoir-drain). Applies symmetrically to EQ
  disable: filtered audio stranded in the reservoir must be drainable even when EQ is
  being turned off (discipline).
- BlockedReason enum's natural ordering IS the canonical precedence:
  `NO_ACTIVE_SESSION → STAGE_NOT_IN_CHAIN → BIT_PERFECT_MODE → DSD_TRANSPORT
  → NON_RESERVOIR_TRANSPORT`. Most-fundamental first.
- `BlockedReason.BIT_PERFECT_MODE` is the third blocking reason in precedence order,
  fired when the session is running BIT_PERFECT policy and the stage is architecturally
  excluded from the signal chain.
- The 5 user-visible Resampler reason strings (`"No active session"`,
  `"Source rate matches DAC"`, `"Bit Perfect mode"`, `"DSD transport"`,
  `"Non-reservoir transport"`) live as `displayText` on the enum — single
  source of truth, regression-tested verbatim.
- The orchestrator surface is extensible: stages register a `DspApplyStage` enum entry
  plus a `StagePolicy` in `DefaultStagePolicies`. Consumers tap the same
  `markDirty` / `applyNow` / `dirtyFlow` / `visibilityTimedOutFlow` / `buttonState` /
  `blockedReason` API surface. Crossfeed and Auditory Compensation are
  live DSP stages (see `StageClassification.DspStage.CROSSFEED` and
  `AUDITORY_COMPENSATION`, both classified at `StageTier.DSP_ACTIVE`) and are managed
  by [`DspChainManager`](#dspchainmanager) with their own per-stage hot-swap locks.
- ViewModel exposes derived state for the Resampler-style consumer:
  `resamplerButtonState: StateFlow<DspApplyDecisions.ButtonState>` and
  `resamplerBlockedReason: StateFlow<BlockedReason?>` are built via `combine`
  of the orchestrator's flows + a shared `sessionConditionsFlow`. MainActivity
  collects them and renders the button — no inline truth table.
- The doctrine lives in code, not in a separate charter file. Codex Entry XXI
  handles classification; the orchestrator's kdoc + this section handle the
  operational layer (per-stage rewind values, blocked-reason precedence,
  visibility timer behavior, integration with drain-swap and the queue layer).

### DSP Chain Configuration Contract

**arch.DSP.1 — Audio-Thread-Only / Configuration-at-Construction-Time (default posture).** DSP stages default to construction-time configuration: bound at session-construction, read-only on the audio thread thereafter. Configuration changes route through the DSP Apply Orchestrator, which flushes the pacing loop via seek and rebuilds the affected stage in a new session. Atomics, mutexes, and partial-state races MUST NOT appear in the hot path. A DSP stage MAY declare a live-apply path that mutates configuration mid-session without orchestrator involvement, but the path MUST be explicitly named and bounded (e.g. the Resampler's filter-mode drain, whose protocol is arch.DSP.1(a)). Silent live-apply is forbidden — any mid-session mutation that lacks a named, documented protocol is a violation of arch.DSP.1.

**arch.DSP.1(a) — The Resampler's named live-apply: the filter-mode toggle.** The Resampler is ONE cascade kernel built in four modes (see Resampler Filter Modes). Its filter mode changes mid-session by exactly this protocol and by no other.
- **arch.DSP.1(a)(i) — The offer.** `offerFilterMode(mode)` (any thread) records the listener's preference, is probed against the memory ceiling at the offer and refused typed (the pending slot and the running mode untouched, the reason returned to the caller). An admitted offer STAGES the successor at once: the kernel is built ahead, off the pacing thread, on the wrapper's own stage thread, keyed by (source rate, target rate, mode; the channel count with them) and by the input-history ring it will share. The wrapper holds TWO staged slots — a toggle slot and a next-rate slot (the next track's kernel, staged when that track is prepared, §TR6(d)) — so a toggle tapped between a track's prepare and its commit cannot destroy the next track's kernel. A staged kernel never installed is destroyed; none outlives the session.
- **arch.DSP.1(a)(ii) — The drain.** On the pacing thread, at the top of the next `readInterleaved`, the wrapper installs the staged successor only when its build is finished AND it is still keyed to the running pair, mode and ring; a key mismatch discards the stale kernel and stages again, an unfinished build is left to finish, and in both cases the running kernel keeps playing and the offer stays pending. No coefficient is built on the pacing thread for a toggle. A refused or failed build keeps the running kernel and the running mode and reports the typed reason (`onFilterModeRefused`), never swallowed. The drain also waits while a crossfade window is in progress, a replay is still discarding, or the running kernel's ring catch-up is unfinished (each completes on reads, so the wait terminates).
- **arch.DSP.1(a)(iii) — Warm replay.** Every input frame the running kernel consumes also passes into the wrapper's input-history ring; the successor is fed the ring from a frame f0 (a multiple of the pair's reduced input ratio Q, so its phase is zero there) and its first K outputs are discarded, so its output continues at exactly the output index the outgoing kernel reached, with a populated history and not from zero. The replay is a catch-up: it is bounded per read, and the outgoing kernel plays meanwhile, so no read on the pacing thread grows with the pair's ratio. Where the ring holds no lawful f0 (the outgoing kernel at its end, no description for either mode, a pair whose window exceeds the ring's bound, replay disabled) the toggle is a DECLARED cold splice, logged, never silent: the outgoing kernel's look-ahead is then flushed into the tail ahead of the successor's output and the successor starts empty on the continuing input.
- **arch.DSP.1(a)(iv) — Retirement without the flush.** On a replay the outgoing kernel gives up only the output it had already produced (its overflow); its native flush is NOT drained, because the flush zero-extends past the point at which the stream continues (the flush belongs to the gapless swap and the track end, Law TR6(d)).
- **arch.DSP.1(a)(v) — Across the phase class.** Linear-phase and minimum-phase modes differ in group delay, so exact replay cannot hold; both kernels run for a window — the successor's tail at the output rate, floored at `WarmReplay.FADE_MIN_MS` (10 ms) and capped at `WarmReplay.FADE_MAX_MS` (150 ms) — fed from the one ring, and their outputs are mixed with complementary linear ramps, so the time-axis step is not a click (`WarmReplay.CROSSFADE_ACROSS_CLASSES`). A newer offer waits until the window ends; a drain-swap commit or a cut inside the window ends it at once.

  On the engine lane the toggle is delivered by Apply Now (charter D5) and is LIVE: the ceiling is probed before anything moves, the rewind seek is the reservoir term plus the new kernel's tail, then the mode is offered. The seek reset clears the ring; a build still running at the seek lets the outgoing kernel refill the ring, and the later install plans a warm replay or a fade; only a build finished before the seek yields a cold start, at the seek position, where it is lawful.

Silent live-apply remains forbidden: a mid-session resampler change that does not pass through this protocol is a violation of arch.DSP.1.

**arch.DSP.1(b) — The Passage's named live-apply.** The config is immutable, published through one @Volatile reference, read whole once per chunk by the pacing thread. The hold and its states belong to the pacing thread alone. No lock and no read-modify-write atomic in the hot path. A slider change applies from the next engagement; a held tail keeps its length.

**arch.DSP.1(b), the stretch plan (charter.C1(a)).** The next and outgoing tracks' beats are read from their measurement rows off the pacing thread, once per pair, and travel on the same config. At engagement the host may latch a plan: h held output frames stretched to a span = round(h·s), s the ratio of the incoming beat period to the outgoing, h chosen so that the measured beats coincide across the chain's delay (the graphic EQ's block, the room's block and its impulse peak). A stretched mix never lasts longer than the unstretched fade would and never under half of it. The plan is decided one second before the longer of h and the unstretched length; refused, the unstretched engagement applies. The held frames are stretched only as the mix pulls them; the mix, its law and its edges count span, the session's target drops by h. A held length, chain delay or stage state that no longer matches the plan at the arm, or chain ring-out that entered the hold, drops the plan: the held frames, h of them, take the unmatched crossfade over their own length. A chain change during the mix leaves the latched plan running, so the beats may part by the change in delay. For a skip fade the two tracks' beats ride the T14 request and the plan is made at the cut: the withdrawn frames first play on alone, less than one outgoing beat, until the beats coincide; the mix then counts span and pulls h = round(span / s) of them through the stretcher. A wait with h or the span that does not fit the withdrawn frames, a changed or changing chain delay, an earlier mix still sounding at the cut, a position that is not exact after a seek, or a late incoming track leaves the unmatched skip.

**The edge queue:** a second Passage-owned, pacing-thread-only structure, one entry per crossfade whose two levels differ when the sink carries normalization, in wire order. Other threads read one @Volatile immutable (front, pending) pair, republished on every append, pop and clear and on the per-chunk compare, and only when it changes: no lock, no read-modify-write atomic, no allocation per chunk. An entry pops when the deployed position (emitted frames less the sink's source depth) reaches its edge frame. Normalization writes route UPDATE_PENDING while the front edge is pending.

*Under HARDWARE:* with a usable volume control, an entry carries the outgoing state (the `displayed` value class), which the heard-level resolver answers while that entry is pending; a toggle leaves it in place. Each pop, and a seek's disposal of a non-empty queue, fires the engine's one coalesced HARDWARE resync.

At the T14 cut an edge at or behind the cut (the last guard before it) is kept and fires its step at its crossing, as the native FIFO keeps an entry at or below the cut; only edges beyond the cut are dropped, the cap applies at the first moved one, and the outgoing state is the first beyond-cut entry's, else `displayed`; the kept entries are re-based to the post-cut frame domain, ahead of the skip's entry, and the skip's level callback receives that outgoing state by value.

**arch.DSP.1(c) — The EQ and Convolver stage edges.** The EQ and the Convolver change mid-session by exactly these protocols and by no other.
- **arch.DSP.1(c)(i) — Same-geometry kernel change (H1).** A graphic EQ edit at the session's rate, and a room IR swap with the room on, are PREPARED off every lock and off the pacing thread on `DspChainManager`'s scope (the IR resample with them): the native plan or kernel is designed in full (double-double, the EQ pre-gain FOLDED into the graphic FIR before its one rounding) touching no live state. The commit is keyed by a monotone configuration generation, the processor's identity and the adoption gate (`!_sessionAdopting`), all checked under the stage's hot-swap lock on every request path (immediate and debounced); a stale or superseded preparation is discarded.

  **I-ADOPTION-GATED, for the Convolver:** the adoption gate drops the apply, never the act. The room's delta act has already written the engine's intent; a hot-swap that lands while a session is being adopted drops at the gate, and a build in flight when adoption begins is voided at its commit (`convolverKeyHolds`); when the LAST adoption ends (`endSessionAdoption`, count zero, with a live paced session, the check and the apply under `convolverHotSwapLock`, called from outside every lock) the room is reconciled against the intent, and it is a no-op when the adopted processor already holds the wanted IR. A room act is reconciled at the end of adoption; never lost. (EQ, crossfeed and auditory compensation still drop it: the user re-applies.) With a live session the change is a WARM FLIP, never a switch at a block boundary: the prepared change becomes the incoming form, warmed from the stage's input-history ring and crossed over the prime-held window of arch.DSP.1(c)(ii)-(iii), so the old filter's sound passes into the new one without a step (SEAMLESSNESS BEFORE EFFICIENCY). Only with NO live session, when nothing plays and no window could advance, does the EQ plan commit in O(1) under `nativeCallLock`: a pointer exchange that keeps the frequency-domain delay line, the partial-block rings and the output ring. That plan commit reports a STATUS and hands the old plan through an out-parameter; a handle is never judged by its sign (arm64 tagged heap pointers are negative as `jlong`). The retired plan, or a flip's retired state, is freed off the pacing thread. Diagnostic caches (peak, pre-gain, mode, IR descriptors) are set at commit, never at request.
- **arch.DSP.1(c)(ii) — Latency-changing edges (H2).** EQ on/off, graphic↔parametric, a refused or failed swap, room on/off and the room's policy retirement change the stage's group delay, so exact continuation cannot hold. The stage runs a STAGE-INTERNAL crossfade (`common/StageCrossfade.kt`, the helper lifted from arch.DSP.1(a)(v) and shared with the Resampler): the outgoing form plays at full weight until the incoming form's prime (its pre-roll zeros) has drained — the PRIME HOLD — and only then do complementary linear ramps run over `CrossfadeWindow.framesForContentFloor` = 4·max(outgoing tail, incoming tail), clamped to [10 ms, 150 ms], so the window is never shorter than the latency step |ΔD| and no input frame's total content weight falls below 0.75. No frame is cut.
- **arch.DSP.1(c)(iii) — Warm and declared cold.** The EQ-internal flip graphic↔parametric warms its incoming form from the processor's own input-history ring (built at processor construction, pacing-thread-only), bounded per read — an incoming graphic FIR by filling its delay line with forward transforms only, an incoming parametric cascade by replaying the ring through its biquads with the output discarded (biquads do NOT settle in milliseconds: a low or high-Q band rings for hundreds of ms, so a cold parametric entry would play its settle at full weight after the window) — then a catch-up replay whose output is discarded; the window opens at the catch-up's end, and any of the incoming prime the replay has not yet drained is covered by the prime hold. Where the ring holds fewer frames than the incoming graphic kernel's taps, or the warm cannot read its history, the flip is a DECLARED cold start, logged, never silent. The ring is cleared at every reset, so until it wraps it holds the stage's whole history since that reset and a parametric warm is exact. DECLARED standing residue: once the ring has wrapped, bands whose settle outlasts its span (about 1.58 s at 44.1 kHz, about 91 ms at 768 kHz) keep a residual transient. This is declared here, not flagged per flip. The room keeps the same input-history ring and warms an incoming state for a live IR change the same way, by forward transforms only (`nativeWarmFromHistory`). Absent→present edges (EQ enabled from off or from a neutral table — `EqConfiguration.isFlat()`, the bands, preamp AND headroom all neutral — and the room switched on) are a DECLARED cold fade-in from dry, made lawful by the prime hold; a room switched on enters cold from dry, with nothing to warm from. The EQ's construction is untouched by this protocol: a neutral EQ stays absent.
- **arch.DSP.1(c)(iv) — Retirement.** An off edge fades to dry and then RETIRES through `DspChainManager` (the stage's watcher, off the pacing thread): the engine and session fields are nulled under the hot-swap lock, `onDspStateChanged` runs, the HeadroomApplier engages from that republish, and the native handle is destroyed after the 500 ms defer. The pacing thread only flips volatiles. A refused or failed EQ or room commit takes the same lawful path (fade out, retire, rebuild with a declared cold fade-in); no in-place rebuild cuts the stream.
- **arch.DSP.1(c)(v) — Waits and ends.** A window whose session is gone (stop, USB detach, teardown) ends at the stage watcher's next poll (within 20 ms) by the seek's rule, a fade-out retiring and a fade-in or flip completing cold, and a stage turned off with no live session retires at once: no stage is ever left mid-window with no pacing thread to advance it. An edit arriving while a window runs WAITS and is re-applied from the LATEST configuration when the window settles (the room's intent is reconciled at that settle and at the end of a session's adoption); no edge begins while the end-of-stream tail is armed (`FloatPayloadAssembler.holdEdges`), and the tail drains `tailFrames` = max(outgoing, incoming) during a window; a seek inside a window ends it and installs the successor cold, which is lawful at a seek.

  **The room's decay is played out at the end of a stream.** The Convolver's `tailFrames` is block + taps − 1 of the form that is playing (during a flip window, of the larger of the outgoing and incoming rooms), so the ring-out is written whole, never cut, on BOTH lanes (the heretical session loops admit the chain's owed tail past their content bound, and the room's own figure is its length); `WetForm.tailFrames` stays the one-block latency the stage crossfader reads. The graphic EQ's `tailFrames` is likewise block + taps − 1 of the live form (during a window, the larger of the two; 0 when the graphic FIR is not live), and `NativeForm.tailFrames` stays its one-block latency (under the content cut-off law). The chain's owed tail is the sum of the tempered stage's, the EQ's and the room's. A staged gapless join carries the decay into the next track; a cold join (a transport cycle) is the end of a stream and plays the whole decay first. On the heretical lane a joined track change (AudioTrack route, the next track staged in time) carries the decay into the next track in the same way: the effects chain runs above the join and is never told of an end between tracks. Every other heretical track change is a cold join: the chain's whole decay (the room's, and the graphic EQ's ring-out) plays between tracks, a pause about as long as the loaded room. The published position never runs past the known duration while the decay plays.

  **A room that fails to build is stated on BOTH lanes, never dropped silently:** the engine lane states it as a typed fact (`RoomBuildFailure`, derived live: the room is wanted and none is built) in the Convolver's own row on the Pipeline Card; the heretical lane states it in its DSP warnings. The heretical lane builds these stages at session creation only, so a session of several joined tracks keeps the stages it began with, and has no edges.

Silent live-apply remains forbidden: a mid-session EQ or Convolver change that does not pass through this protocol is a violation of arch.DSP.1.

**arch.DSP.1(d) — The tempered stage.**
- **arch.DSP.1(d)(i) — The slot.** `TemperedProcessor`, first in the float chain, ahead of the headroom block, on the ordinary path and on the end-of-stream flush; `y = H_t·(x + σ·synth(x) + g·(a + k·d(t))·LP1(x) + u·HP1(x))` in double (three tiers; **the upper term**, `HP1` a first-order high-pass at `TemperedConstants.UPPER_CORNER_HZ` (3 kHz) from `ButterworthDesign.highPass` at the rate the stage runs, `u ≥ 0` the compensation's size (`Tempered.upperGain`). The upper term is no tier and has no control: **its size is a function of the lift's modelled loudness alone**, `1 + u ≤ √E₀` with `E₀` the K-weighted energy of the three tiers; no figure measured from the track's upper band may raise or aim it, and stored upper-band loudness figures may only REDUCE it, so that the term's own gain never carries the top of the upper band above its unprocessed level once the level is returned (proven at the shelf's top and in K-weighted energy; the reach of "never past dry" below the top is not claimed here). A later term amends this clause by name), LP1 the scan's own first-order low-pass at `f_c` from the same `ButterworthDesign.lowPass` call; `synth` the sub-octave synthesiser selected by corner from a bank built at construction, `d(t)` the punch follower on the channel mean. Built for every float session whose policy admits the chain (identity costs nothing and leaves every sample bit-identical); its ring-out joins the tail the flush owes, sized from the filters' live state down to one 24-bit LSB. On the heretical lane the stage is built only when the track resolves and the slider is above 0 (the Tempered bit is read once per `create`, with no rate, and joins `dspActive`); it runs at the source rate, ahead of every other processor: alone before the resampler on the AudioTrack path, where the EQ, crossfeed, compensation and room run after the resampler at the output rate; first in the one chain before the resampler on the AAudio path; its ring-out joins the tail of the chain it runs in, and a construction that throws leaves the stage absent and the session says so.

  **The gate.** The engine's slider field carries the gate's SOURCE term: it holds the listener's notch when the BassPrint switch is on and the normalisation source in force is LOUDNESS, and 0 otherwise (`TemperedPreferenceStore.gateOpen` and `effectiveNotch`, the one predicate). On the USB lane a closed gate is therefore the slider at 0 to the stage, the publisher, the credit and the DSD demotion alike. Penitent closes the gate too, by a second term that is NOT in the field: the heretical lane, the only reader of the field on that path, reads its notch once per `create` through the gated read (`getTemperedNotch`) and builds at 0 under Penitent. A new reader of the field on the heretical path must go through that read. The gate writes nothing to the stored switch or notch.
- **arch.DSP.1(d)(ii) — The publication.** `TemperedPublisher` resolves the playing track's row at the live slider and under the session's assembly policy (the policy the session was assembled under, stamped at its cold start and dropped when that session ends, so an idle resolve reads the live policy) and never latches a resolution; the stage's `a`, `H_t` and the upper term's size change only at a reset site.
- **arch.DSP.1(d)(iii) — The reset sites and the chain-time / write-time split.** A pre-hold stage resets at `placeBoundary`'s ENTRY, before the Passage hold and before any deferred body, so B's first chunk (the read is truncated at the index) is processed from rest under B's own resolution on every route (plain placement, Passage RELEASE and MIX, DSD continuation); post-hold gain stages keep writing in the deferred body. The T14 cut carries B's resolution in its request and the cut resets the stage unconditionally after its flush. A cold start at 0 starts from rest; a seek (the seek binder's roster), the Apply Now rewind and every restart at position are mid-track reset sites. A change of the normalisation source that opens or closes the gate re-feeds the effective notch and applies through that same Apply Now route at once, exactly as a slider release does: on PCM the rewind, with arch.DSP.1(d)(v)'s fade; on a DSD session the regime rebuild of arch.DSP.1(d)(viii); on the heretical lane its rebuild. It is no new reset site and no new protocol. On the heretical lane every seek, rebuild and route-disconnect resume is a fresh `create`, and its reset is that `create`'s: position 0 is a reset from rest (a fresh stage at frame 0 is a cold start); a position above 0 is a mid-track reset at the REQUESTED source-domain frame, on every decoder (FFmpeg, libFLAC, MediaCodec) and for a DSD source at the decimated seek frame, exactly as the USB seek binder resets at the requested frame: no landing is read, and a seek never makes BassPrint step aside. A decoder that lands early (a lossy frame, MediaCodec's previous sync point, a failed seek) leaves the follower's decimation phase off the scan's grid, as the USB lane's own frame-granular decoders do; the overshoot is bounded and counted by the session's clip ledger (a recorded residue). The identity of the request one `create` builds (songId, URI, MIME, DSD witness) is ONE read of the queue's current track, as USB reads its one request. Recorded residue: a queue tap (a new queue, a queue jump, removing the playing entry) landing during a build can briefly start the track the queue has left, whole and coherent, until the queued stop lands.

  **One build at a time.** As the USB successor joins the prior creation, the heretical lane holds ONE session build in flight (`HereticalQueueWorker.launchBuild`): every create (play, natural advance, next, previous, the seek and rebuild restart) cancels the prior build and begins only after it has ended, and `stop()` ends the build in flight before it tears down the session. A build superseded after its `create` returned RELEASES its session in place (AAudio `close()`; the AudioTrack and DSD sessions return from `start()` before opening the sink) and never hands it to the lifecycle manager: no row, no controller move, no event, no sound. Beside it a running session may hold one staged next track (`HereticalJoin`): a decode chain only, never a session or an output; every end of the session retires it without waiting, and a chain that arrives late closes itself. With a transition or skip length above zero, `HereticalCrossfadeSource`, between the effects and the gain stage, reads the outgoing track ahead into a hold, at most one extra chunk per chunk written and only while the output holds at least two thirds of its capacity, and sums the held tail with the staged track's opening. With both lengths at zero it holds nothing and passes every frame on. Recorded lane residues: a stalled network open (MediaExtractor, no timeout) holds stop, skip and the flip to USB until it returns (under the accepted Wayward network ingress); a network stream cut within 5 s (or 2% of its length, if more) of either stated length, or lacking either, ends as a completed song, as may an MP3 cut where the bytes received, at its stated bitrate, come within 5 s of its stated length; a natural advance outside `skipMutex` can still land between `endBuild` and the session stop (pre-existing).

  **A release during a build, and a same-track relaunch.** As USB re-marks the stage at a new session's first snapshot, the heretical collector re-marks TEMPERED once per new session (its `sessionStartTs`) when the built notch differs from the live slider, so a release made while a create was in flight is applied; as USB's publisher keeps the row it holds for a same-track relaunch, the heretical factory reuses its last landed read for the same (song, notch, policy) with no read, holds no failed read, and clears it at any create for another song. On the Penitent deferred-output arm the stage is reset after the seek is applied and before the sink starts. The AAudio reconnect swaps the sink and keeps the chain: the signal is continuous, so there is no reset.
- **arch.DSP.1(d)(iv) — The named exception, for this stage alone.** The stage drops its ring-out at a join; no other stage may cite it against the no-cut-off law.
- **arch.DSP.1(d)(v) — The mid-track fade.** After a mid-track reset the stage's ADDED contribution fades in over `CrossfadeWindow.MIN_MS` (10 ms) by `CrossfadeRamp`'s complementary linear law; `H_t` applies to the dry signal from the first sample. It is a function of time since reset only, never used at a join. The upper term is part of that added contribution and fades with the lift, in tier 1's wet leg (a continuity rule, so that a high-pass started cold mid-track enters under the ramp and not as a step); from rest it applies at once, its filter seeded with the track's first sample so that it enters with no step (the bound is unaffected, the seed being a prehistory held at that sample). Tier 2 takes no fade: after a mid-track reset its divider is fed zeros until the tail ℓ1 of both composite fronts (the source band-pass, then each all-pass branch of the quadrature pair) falls to 1e-3, a margin `√2·P_full`·1e-3 carried in the bound beside `P_A·(1+ε_A)` and the absolute rate term (the phase-halving divider: `|out| ≤ A` for any divider state); tier 3's `d` is held at 0 for the follower's settle window (2.212 s, derived) and its decimation phase is set from the track frame at every reset.
- **arch.DSP.1(d)(vi) — What a limiter is (ratified).** Any gain, clamp or saturation whose value depends on the signal's level, instantaneous or enveloped, and whose effect is to hold the output below a ceiling. Every bound in the stage is a per-track constant fixed at scan time or a function of time since reset, so the stage holds no limiter. The upper term's size and its clamps are likewise constants of the track, the slider and the session's rate, resolved before the track plays.
- **arch.DSP.1(d)(vii) — The rate contract.** The USB lane runs the stage at the specification rate and the heretical lane at the source rate; the scalars are measured at the source rate (DSD through the production decimator); the coefficients are designed at the rate the stage runs; on the heretical lane the stage's resolution that feeds the credit is made at the chain's TRUE source rate (for a DSD-decimated source the decimator's intermediate rate: the lane's decimator and the scanner's share `selectDsdIntermediateRateHz`'s candidates and one native core, so the row's scan rate is the key), never rate-free.

  **The upper term's peak is bounded without a meter of its own:** at every rate the term enters `B` as `2u·P_full`, since the first-order high-pass's impulse response has ℓ1 norm below 2 and that bounds the true peak of its output by twice the true peak of its input; the scan's stored upper-band peak is NOT read by the bound (the 4× meter under-reads a high-passed peak by up to 3.5 dB on clipped content near half the sample rate, pinned by test); a rate whose Nyquist is at or below the corner runs no upper term.

  **No heretical ceiling margin.** The heretical stage runs ahead of the lane's resampler and of every other processor (on the USB lane the whole chain runs after the resampler). It holds its own output to the file's peak through `H_t`, as on USB; the resampler's overshoot after the stage is treated as this lane already treats it for every dry or EQ'd file. No gain cap is keyed to the filter mode, and a filter-mode change while the stage runs is the lane's live hot swap, unchanged from before the stage. No limiter is added.
- **arch.DSP.1(d)(viii) — Native DSD.** A resolvable track at a slider above 0 demotes native DSD or DoP to PCM, shown (a track at or above the notch's target is not resolvable, since the stage only lifts, and keeps native DSD or DoP); a session whose regime is fixed native or DoP publishes identity until DSD_REGIME_REBUILD or the next build, and a DSD successor whose resolvability differs changes regime through the format-change route, with its gap. On the heretical lane the same holds: a resolvable track declines native DSD and plays as PCM, shown; a session already on native DSD stamps credit 0 and publishes identity until the next PCM build.
- **arch.DSP.1(d)(ix) — The USB clip margin and the session's policy.** When a USB session's stage holds tier 3 across rate families (`known_issue_tier3_cross_family_follower_grid`), the DIGITAL applied level is lowered by a clip pad, `TemperedResolution.crossFamilyCeilingMarginDb`, hand-figured from the stage's form (at most 0.248 dB at the full slider, 0 within one family or with tier 3 withheld; the figure rests on `B ≥ P_full + T3`, which the upper term's place in `B` only strengthens), on every outcome of the loudness level, a boost and a cut alike (so the pad is never doubled with the boost bound); HARDWARE takes none (the Feature Unit carries no digital pad). The resolution carries the pad beside the credit (`LoudnessLevel.marginDb`, from one evaluation), so the native pair, the displayed level and the parity read one value. The cold start also stamps the policy the session was ASSEMBLED under (`TemperedPublisher.assemblyPolicy`): a session built under a policy that refuses the chain resolves identity at every join and reset site, its credit 0, whatever the live policy has become; a session built under one that admits the stage and switched live to one that refuses it keeps the stage until the next track (the session's policy governs).

Silent live-apply remains forbidden: a mid-session change to the stage that does not pass through a reset site named here is a violation of arch.DSP.1.

**arch.DSP.2 — Convolver: mid-session IR hot-swap is lawful.** The Convolver lives on the live-DSP track maintained by [`DspChainManager`](#dspchainmanager). With the room on, an IR swap is the same-geometry kernel change of arch.DSP.1(c)(i), a warm flip; room on, off and policy retirement are the stage edges of arch.DSP.1(c)(ii)–(iv). The room's writers, its reconcile (`applyConvolverHotSwap`), the reservoir drain on Apply Now, the old handle's release and the IR re-resample are stated once, under [`DspChainManager`](#dspchainmanager) (The room's intent; IR re-resample).

**arch.DSP.3 — Private graphic-EQ convolver state.** The graphic-EQ FIR synthesis path owns a private convolver-state instance that is isolated from the user-supplied IR convolver stage. The two convolver surfaces may coexist in the same session without sharing state. A graphic edit at the same rate swaps this state's kernel in place, keeping its history (arch.DSP.1(c)(i)); graphic-mode entry and exit run beside the outgoing form as a warmed or declared-cold incoming state under arch.DSP.1(c)(ii)–(iii), never as an in-place reset of the playing state.

**arch.DSP.4 — Equalizer frame-count preservation.** The equalizer stage returns exactly the frame count handed in. Internal block-buffering used by the graphic-mode FIR path is transparent to the pacing loop. This invariant is load-bearing: the pacing loop's clock coherence depends on strict frame-count preservation across every DSP stage.

**arch.DSP.5 — Randomized-DSP seeding per session.** Randomized-DSP stages (RNG-driven dither, TPDF, and any future stochastic processing) reached by the production engine MUST re-seed their generator state per session from a non-replayable source (monotonic clock, system entropy, or equivalent). The re-seed prevents cross-session correlation in random output and ensures dither decorrelation across reconnects. This is the invariant; the TPDF LCG at the native transport is the first named instance. Two narrow exemptions apply: (a) process-lifetime singleton fallback sources that are unreachable from the production engine and exist only to satisfy null-source callers outside the engine's session path; (b) test harnesses that supply deterministic seeds via isolated save/restore patterns for golden-vector verification.

**arch.DSP.6 — The chain is not bent for older hardware (Foundational).** The DSP chain's ordering and structure are never altered to accommodate weak or older phones: no fusing of stages, no reordering of stages (crossfeed, aux and the rest), no special-cased topology. Real-time cost is priced against current flagship-class hardware; older hardware serves only as a lower witness. Where older hardware falls over its budget, that is recorded as a known issue and is never cured by contorting the chain. Precision and cost cures inside a single stage (a faster transform, dropping a provably free pass) remain lawful.

### HotSwappableResamplerSource

Float sessions under any fixed-output-rate policy (WIDE or single-rate DAC) have a
**`HotSwappableResamplerSource` (HWSS)** as a permanent layer between `SwappablePcmSource`
and downstream consumers.

```
FlacPcmSource / decoder (native rate)
  ↓ current of
SwappablePcmSource                 ← T14: swapSource() (Law T11)
  ↓ always wrapped by
HotSwappableResamplerSource        ← T14: reconfigure(newSourceRateHz) (Law T14(b))
  ↓
[channel-map / other TransformationFactory layers]
  ↓
FloatPayloadAssembler              ← EQ, crossfeed, headroom, packing
```

- **Bypass mode:** when `inputRateHz == outputRateHz`, HWSS is a zero-overhead passthrough.
  `sampleRateHz` always returns `outputRateHz` (= spec rate) — downstream layers never see a
  rate mismatch; `TransformationFactory` does not double-wrap.
- **Active mode:** holds a `NativeResamplingPcmSource` (the resampler cascade, one kernel for every pair) with the
  correct ratio. Reconfigured on the **pacing thread** with the source swap. Inside the T14 gate's
  `is SwappablePcmSource` branch it is `reconfigure(newSourceRateHz, keepOutgoingTail = false)` — a USER CUT: the
  outgoing look-ahead, the queued tail and any pending boundary action are DISCARDED, and at an unchanged rate the
  kept kernel is reset as a seek resets it (Law T14(b)). Inside `onSwapCommitted` at a gapless drain-swap it is
  `reconfigure(newSourceRateHz)` — the outgoing kernel is RETIRED and its look-ahead drained into the join (Law TR6(d)).
  No gap between source swap and ratio update. The mode a conversion is built under is FIT-FIRST: the listener's
  preference when it fits the memory ceiling for the pair, else MATHEMATICAL when that fits (the owner publishes the
  divergence, `onModeFallback`: tell, do not skip), else the build refuses typed.
- **`currentInputRateHz` field** — `@Volatile private var` (written on the pacing thread; the offer-time ceiling probe
  reads it), tracks the current configured input rate with sentinel `-1` at construction. Same-rate `reconfigure()`
  calls (§I-0-4 no-op guard) on the gapless path return immediately: existing resampler/bypass state remains valid
  because `inner` (`SwappablePcmSource`) already received the new underlying source via `swapSource()`; on a cut the
  same-rate call resets the kept kernel.
- **`NonOwningWrapper`** — intercepts `close()` so that when the old resampler instance is closed, it releases native
  DSP state without closing the underlying `SwappablePcmSource`. It is also the one tap every consumed input frame
  passes: it counts them (the exact-totals basis of the boundary index, below) and records them in the
  input-history ring that warm replay primes from.
- **The tail queue (retire).** Every replacement of a kernel — a gapless rate change, a bypass transition, a
  filter-mode toggle that cannot replay — retires the old one: its unserved overflow and its native look-ahead (flushed to
  a finite end) are appended to the wrapper's tail queue and served, whole and in order, BEFORE the successor's
  output; `isExhausted` is false while any tail remains. The successor is built or installed BEFORE anything changes, so
  a refused build leaves the wrapper as it was. A cut and a seek clear the tail.
- **The boundary is an output index** (Law TR6(b)). `atOutgoingEnd(action)` registers the drain-swap's placement
  (marker, offset, normalization staging) at the stream index where the outgoing track's output ends, computed at
  the commit from the kernel's exact totals; reads are truncated at the index and the action runs when the stream has
  been returned up to it.
- **Bypass → kernel.** A swap from a bypassed source into one needing a kernel (the committing read returned the
  incoming track's first frames raw) is detected through the replacement epoch and those frames are handed to the new
  kernel as its first input; none is returned as audio, none is dropped.
- **The running mode.** The wrapper's `filterMode` is the mode in force; an offered mode is pending until the drain
  (`preferredFilterMode` is the listener's last ask, re-asked at every rate change, never latched). The Pipeline
  Card, the diagnostics and the `onFilterModeApplied` callback carry the RUNNING mode (derived from the wrapper),
  never the stored preference.
- **The filter-mode toggle** is arch.DSP.1(a): offer, staged build, drain, warm replay, retirement without the flush.
- **Declared divergence of the heretical twin** (Heretical Mirror Register, `Doctrine/heretical_mirror_register.md`). The heretical lane carries its own
  `HotSwappableResamplerSource`. It has the gapless boundary index (`atOutgoingEnd`), and no T14 cut (`reconfigure`
  takes no `keepOutgoingTail`) and no seek-reset (a seek on that lane is a restart: a new session,
  a new wrapper); its `offerTargetRate` / `drainPendingTargetRate` have no production caller (dormant, declared). The
  filter-mode toggle is that lane's production path of the warm replay (the engine lane's rides an Apply Now seek).
- **`isResamplerActive: Boolean`** — read by `recomputeLiveFidelity()` (engine thread, via
  `AtomicReference`) to manage `RESAMPLER_IRON_FURNACE` dspChain membership.
- **Engine-thread post-T14 duties (Law T14(b)):** after `ack.await()` resolves with `T14Result.Success`,
  the engine thread calls `onT14ResamplerCommitted(newInputRateHz)`. `activeDspProcessingRateHz` carries the
  session-invariant spec rate; no T14 write to it occurs. The call:
  1. `recomputeLiveFidelity()` — updates `RESAMPLER_IRON_FURNACE` dspChain membership
  2. `updateDiagnosticsResamplerConfig(newInputRateHz)` — pushes updated `ResamplerConfiguration` (or null) to
     `EngineDiagnosticsPublisher`, assembled from the built kernel's `describe` (stage list, delays, bytes) and
     the running mode, never from constants
- **Build placement and the user-skip bound.** A kernel is built ahead, off the pacing thread, wherever a window
  exists: the next track's kernel is staged when that track is prepared (`stageForRate`, keyed by source rate, target
  rate and mode) and the gapless drain-swap installs it finished; a toggle installs only a finished staged kernel
  (arch.DSP.1(a)). A user skip has no prewarm window of its own: the kernel a T14 cut installs is the staged next-rate
  kernel when one is finished for that rate, else it is built inline, inside the atomic unit — bounded by the memory
  ceiling (refused typed at admission, never at the cut) and, for the linear-phase modes, measured: create ≤ 5.6 ms
  on the SD855, `describe` ≈ 1 µs, inside one pacing chunk (≈ 10 ms). The minimum-phase modes' create figure is
  unmeasured.

### ConvolverIr Auto-Resample

The partitioned overlap-save convolver requires the IR to be resampled to match the session's
output rate. IR auto-resample keeps that match across session rate changes.

- **`ConvolverIr.rawSamples: FloatArray`** — retains the raw IR samples exactly as loaded from
  disk, before any resampling. Populated by `IrLoader` through the full load path.
- **`ConvolverIr.loadedIrSourceSampleRateHz: Int`** — the IR's native sample rate as loaded from
  disk. Drives the resample ratio at session-build time.
- **Session-build-time re-resample:** When `SessionFactory` builds a new session and the prior
  IR's `loadedIrSourceSampleRateHz != newSessionRateHz`, the resampler `MINIMUM_PHASE` cascade (the minimum-phase
  transforms of the cascade's stages — the same kernel as playback) runs again over the retained `rawSamples` in one
  call over the IR's leading portion (capped as the dispatcher entry above states), producing fresh coefficients for the new convolver
  instance. Expensive compute runs on `Dispatchers.IO`; only the short check-commit section
  is serialized via `convolverHotSwapLock`.
- **`DynamicTruth.convolver.activeIrSampleRateHz`** — tracks the rate at which the IR is
  currently being convolved (= new session rate after resample). Pipeline card displays a
  "loaded at X kHz / active at Y kHz" annotation when X ≠ Y.
- **Resurrection guard:** The writers of `loadedConvolverIr` (the room's intent, part 1, under
  [`DspChainManager`](#dspchainmanager)) are serialized through
  `synchronized(convolverHotSwapLock)` using a reference-identity guard (`loadedConvolverIr !== ir`),
  closing the null-`sourceUri` equivalence hole affecting synthetic/test IRs.

### Prewarm Payloads (SessionPayload sealed hierarchy)
| Payload | Session family | Contains |
|---------|----------------|----------|
| FloatPayload | Float (FLAC/FFmpeg) | BufferedSourcePipeline.Pipeline |
| IntegerPayload | Integer bypass | BufferedByteSourcePipeline.Pipeline |
| DopPayload | DoP | DsdByteSource, DsdStreamInfo, DsdRate |
| NativePayload | DSD Native | DsdByteSource, DsdStreamInfo, DsdRate |
| ModulatedPayload | DSD Modulated (the creed) | ModulatingDsdByteReader, ModulatedStreamSpec (a sibling of `StreamPayload`; no `DsdStreamInfo`) |
| DsdPcmFloatPayload | DSD→PCM | BufferedDsdPcmPipeline.Pipeline |
| DsdJoinPayload | DSD→PCM (gapless join) | DsdByteReader, DsdJoinKey, the decimated PCM SourceFormat; staged as a continuation of the live pipeline, else as a DsdPcmFloatPayload over the same reader |

The table lists payload shapes, not signal domains: seven shapes carry the five domains.

## Fidelity System (Foundational)

7 tiers: BIT_PERFECT (amber), DIGITALLY_ATTENUATED (white), LOSSLESS_PROCESSING (warm white), LOSSLESS_PROCESSING_ATT, DSP_ACTIVE (blue), DSP_ACTIVE_ATT, DSD_MODULATED (the creed's render, `RenderTruth.ModulatedDsdRender`). `· ATT` suffix when digital volume is ON. DSD_MODULATED is decided first, from the chain stage `PCM_TO_DSD_MODULATION`, before the DSP_ACTIVE > LOSSLESS_PROCESSING > BIT_PERFECT aggregation (otherwise the lawful downmix stage would demote a modulated render to DSP_ACTIVE).

DIGITALLY_ATTENUATED is preserved in the enum but is structurally unreachable under the sharpened quantization doctrine — DVC engagement always involves a multiply followed by truncation, which is itself a quantization step that routes through LOSSLESS_PROCESSING_ATT. The tier is kept.

DSD fidelity: Native = BIT_PERFECT, DoP = LOSSLESS_PROCESSING, PCM fallback (decimation) = DSP_ACTIVE (decimation is lossy DSP). With DV: DSP_ACTIVE_ATT.

### Fidelity Policy — the Four USB-Engine Values (Foundational)

`FidelityPolicy` carries six values in the order `WIDE`, `SOURCE_MATCHING`, `BIT_PERFECT`, `MODULATED_DSD`, `HERETICAL`, `PENITENT`. The first four are the **USB-engine values** — the only ones the Engine admits (`PlaybackEngine.setFidelityPolicy`, a positive allowlist); the last two are the wayward pair, which fork at `PlaybackService.applyFidelityPolicy` before the Engine is invoked. The policy is persisted by `.name` (the name `MODULATED_DSD` is frozen).

**`MODULATED_DSD` is a posture, lit by the picker.** It names a creed — a PCM source modulated to native DSD in the float domain — whose modulating session is the native modulator with the session family and its typed voice. The picker is the one production write path (below). Throughout, the Engine refuses the value unless the attached DAC has a witnessed native DSD alternate at a rate the modulator produces - the ADMISSIBLE set, `modulatedDacAdmissibleRates` (witnessed native alternates with a profile, intersected with `DsdModulatorSupport.TARGET_RATES`), never the raw native set (a DAC whose native DSD lies only above the modulator's targets is refused as one with none, so the row never enables onto a state where no track can play) (`fidelityPolicyRefusalFor` → `FidelityPolicyRefusal.NO_WITNESSED_NATIVE_DSD_ALT`, returned by `setFidelityPolicy` and by `fidelityPolicyRefusal`, and returned typed by `PlaybackService.applyFidelityPolicy`; a refusal at the service's relay or at `acquireUsb` re-aligns the selected policy to the Engine's. The typed return value is the channel; the listener-facing surface is the picker's, below).

**Two postures, one derivation.** Two siblings of `isHeretical()` carry the posture, because the creed's refusals are not BIT_PERFECT's. `FidelityPolicy.refusesSoftwareVolume()` is true for the creed alone — the creed's own posture; BIT_PERFECT permits digital volume ("its sole heresy"). `FidelityPolicy.refusesProcessorChain()` is true for BIT_PERFECT **and** the creed — the chain refusal they share (EQ / convolver / crossfeed / auditory-comp).

**A policy change takes effect at the next track, as for the sacred three: the derivation keys on the session's policy.** The effective software volume is a pure function of a policy, `GainController.digitalVolumeEffective(policy)` = `digitalVolumeEnabledLive && !policy.refusesSoftwareVolume()`. The Engine evaluates it for the **current session's policy** (`PlaybackEngine.digitalVolumeEffective`: the Iron Seal's captured structural policy, the adopted regime's policy for a DSD session, the live policy only when no session exists) — read by the structural-stale detector and by the rocker router and volume-panel scale in `PlaybackService`, so inside the window the rockers stay on the sink the playing session was built with — and, at the capture sites, for the policy of the regime **being assembled** (the dispatcher's and the queue bridge's snapshot lambdas), so a creed session is built with the volume off and a WIDE session built after leaving the creed is built with the volume as stored.

The Settings DVC switch greys on the Settings lock base of `registry.L12` (the session's policy while the USB pipeline is active, else the live selection) and is a presentation projection of the same formula (it inlines `stored && !lockPolicy.refusesSoftwareVolume()`); the EQ / convolver / crossfeed / auditory-comp lockouts read `sessionPolicyOf` with no USB-pipeline gate (`registry.L12`). The service refreshes the volume routing through one collector on the session-start publication (the adopted regime's policy), so every entrance (the service relay, `acquireUsb`, `flipHereticalToUsb`, the ViewModel's direct engine calls) follows the session and a live policy change never re-routes the rockers mid-track. The stored toggle, slider, balance and processor configurations are **never written** by the posture and are restored by leaving it (the `DsdTransportOverride`-collapse-under-BIT_PERFECT precedent: stored preserved, effective derived). The processor enablers (`maybeOverrideDsdSpecForDsp`, the buildFloat EQ / convolver / crossfeed / auditory-comp enablers, `eqStatus`), the five `DspChainManager` hot-swap gates, `recomputeLiveFidelity`, the classifier's override collapse, the dispatcher's latch-clear and the lockout surfaces bind directly to `refusesProcessorChain()`, so a stored-on processor is no enabler under the creed and a DSD file is never decimated to PCM on its account. Readers whose meaning is identity, proof or badge keep deciding by name (the engine's rate setter and the `modulatedRateStale` detector term are the creed's own axis). The hardware (HVC feature-unit) volume avenue is untouched; with the effective volume off, the rockers route to it.

**Regime readers.** `DsdRegimeRouter` routes a DSD file under the creed native-or-refused (`tryNative ?: Rejected(NO_NATIVE_DSD)`; no DoP, no PCM tail), and refuses multichannel DSD as `MODULATED_DSD_UNDELIVERABLE`. `RegimeClassifier` admits a PCM source under the creed through its modulated arm (a `MODULATED_PCM` regime on the native alternate at the live target rate, or a typed `MODULATED_DSD_*` refusal; `sourceKind` makes a file-DSD / modulated boundary a REGIME_BREAK), and collapses any `Force*` transport override to Auto under it (stored value preserved); the same collapse holds under Wide and Bit Perfect, so Source Matching alone honours the override. `RegimeRanker` never ranks a PCM alternate for the creed. The audio-focus row ignores a duckable transient under the creed whatever the session-captured volume flag says (the focus handler is handed the session regime's policy, the right base: the row follows the playing session and changes at the next track). Phase 2 of the transformation order declares `PCM_TO_DSD_MODULATION`.

**The picker.** The creed is chosen in Settings, in the Fidelity Policy list, by `ModulatedDsdPolicyBlock` (`ui/screens/settings/ModulatedRatePicker.kt`): below the sacred three, behind a `registry.M1.1` body divider (`LuxBodyDivider`), a `PolicyOption` whose click is the creed's **one production write path** (`onPolicyChanged(FidelityPolicy.MODULATED_DSD)` to `PlaybackService.applyFidelityPolicy`, which consults the Engine's typed admission first and is the sole writer of the stored policy); the "Changes take effect at the next track." caption sits below the block and the `registry.M1.2` threshold rule stays the sole rule above Heretical. The row is greyed, with its plain reason beside it, unless the witnessed DAC has a non-empty admissible rate set (the row asks `fidelityPolicyRefusalFor`, never its own rule; the reason names the fact that holds: no DAC witnessed, no native DSD, or - for a DAC with native DSD only above the modulator's targets - "offers no DSD rate the modulator produces"). While the creed is current a sub-block shows the **target-rate dropdown** (`DsdRateDropdown`, the Annex's dropdown generalised so the two cannot drift): it lists only the DAC's witnessed native modulator targets, lowest first (`modulatedDacAdmissibleRates`; what the DAC cannot take is HIDDEN), shows the **effective** rate, and a **confession line** (`modulatedRateConfession`, one classification: Unset, ClampedToDac, BelowDacFloor, HeldByEngine) states in plain words why the rate in force differs from the stored choice. A selection runs the **selection door** (`PlaybackService.selectModulatedTargetDsdRate`), in the house write-ahead order: `saveModulatedTargetDsdRate`, then `engine.setModulatedTargetDsdRate`, then `engine.clearModulatedRateCap()` unconditionally. The picker's three inputs (stored rate, Engine-held cap, witnessed DAC profile) are one published value (`ModulatedRateInputs`, projected by `SettingsViewModel` from `PlaybackDiagnostics`), never a copy.

**The DAC leg of the derivation.** `effectiveModulatedRate` first resolves the stored rate against the DAC (`storedRateOnDac`): a stored rate the DAC carries is itself; one it does not carry clamps DOWN to the highest witnessed native modulator target below it; an unset store resolves to the DAC's LOWEST; and when the DAC's floor lies above the stored rate the result is **null** (no rate: the classifier refuses the track typed as `MODULATED_DSD_NO_NATIVE_ALT`, E36 - the Engine never clamps UP and never rewrites the stored value). The cap leg then composes (`min`, never raising). One predicate, `modulatedRateDacRefusal`, is the DAC leg of `modulatedRateRefusal` and the dropdown's filter, so the picker and the classifier cannot disagree.

**Consumption.** A stored creed is never judged against the null-profile window of a cold start: `CreedWitnessTrigger` (`service/`) holds it pending (Bit Perfect stands in, the store untouched) until a DAC profile is witnessed. A witnessed profile **with** an admissible rate (DAC native ∩ the modulator's targets) restores the creed (typed admission, `persist = false`); a witnessed profile **without** one while the creed is pending or current **consumes** it: the store is rewritten to Bit Perfect through the locked body of `applyFidelityPolicy` together with the durable notice flag (one `DataStore` edit), and ONE toast is raised at RESUMED by `MainActivity` from `PlaybackViewModel.creedConsumedNotice`, which then acknowledges the flag. The notice carries the CAUSE the witness saw, decided at the consume instant from the profile witnessed (`CreedConsumedCause`: the container sibling sentence only for a DAC that advertises native DSD in a container the Engine cannot send, otherwise the default sentence) and persisted in the same `DataStore` edit as the flag; the Activity never reads live diagnostics to choose the sentence, and a flag raised by an older build, with no stored cause, reads as the default sentence. No held state, no re-apply, no second notice; a detach (null profile) decides nothing. **One exception, narrowing the consumption rule for this one cause.** The creed offers only rates the DAC ADVERTISED: a rate credited from the fallback probe list because the clock-range query failed (`DescriptorProfile.sampleRatesFromFallback`, gathered as `DacDsdProfile.fallbackCreditedNativeRates`) leaves the creed's target set, while the sacred three's crediting and `nativeProfiles` (first alternate wins) are unchanged, and the creed resolves its own alternate through `creedNativeProfile` (the advertised one first). When the creed is refused ONLY because every offered rate is so credited (`FidelityPolicyRefusal.DAC_RATES_UNREAD`), the witness returns `Hold`. The cold-start pending window is reused: Bit Perfect stands in with `persist = false`, no notice flag and no cause, and the stored creed waits as `pending`. The next witnessed profile applies the creed, consumes it on a true cause, or holds it again. Every greyed or refused surface says the DAC's sample rates could not be read. The processor lockouts speak the creed's own words under it (`LocalLockedByCreed`, provided once at the composition root from `PlaybackViewModel.processorLockedByCreed`; the Apply Now reason via `DspApplySessionConditions.lockedByCreed`), and the Signal Path and Now Playing readouts are untouched (the creed's badge colour remains provisional).

**Divergence.** The creed's global target DSD rate (`PlaybackStateStore.modulatedTargetDsdRate`, **nullable: null = unset**) is a stored intent mirrored to `PlaybackEngine.modulatedTargetDsdRateLive`. The rate a session is built at is the **effective** rate, `effectiveModulatedRate(stored, cap, dac, sourceRateHz)` (`ModulatedRateCap.kt`; nullable result): first the **DAC leg** (above), then `min(dacResolved, cap)`, lifted to the lowest admissible rate in `[cap, stored]` for the source (one predicate, `modulatedRateRefusal`, shared by the classifier, the step-down and the effective-rate lift). It is captured at session assembly as `sessionModulatedTargetDsdRate`, and the structural-stale axis compares the **effective** rate with the session's, **only while the creed is current**, so a rate change under any other policy never forces a transport cycle. A change of the policy itself forces the stale latch (`forceStructuralConfigStale`), and the HC1 latch stays monotonic.

**The Engine-held rate cap and the certainty-gated step-down.** The Engine never lowers a persisted user value: the stored rate stays byte-identical, and the cap is the Engine's own, held in memory and **scoped to the USB connection** (`PlaybackEngine` holds it; it is published on `PlaybackDiagnostics` as `modulatedRateCap` beside `modulatedStoredRate`). It is cleared by a new connection (the `UsbConnectionManager` reset hook) and by the listener selecting a rate (`clearModulatedRateCap()`, called from the dropdown's SELECTION event through `PlaybackService.selectModulatedTargetDsdRate`, even for the rate already stored). It is never an automatic upgrade of the listener's value. A step-down happens only on a **certain** cause: `ModulatorCostWatch` (a time-based window of 3.0 s; a verdict needs at least 10 samples spanning at least 2.5 s, every sample starving on the witness `starvationSilenceFrames` delta, the decoder holding at most 0.35 of the window and the modulator at least 0.80 of the rest; the startup and seek gates are the `DistressCanaryGates`; a gated observation clears the window) yields a `ModulatorCostVerdict`, and `ModulatorStepDown` steps **from the session's rate** one eligible step (`nextLowerModulatedRate`, source-aware), applies a cap only when the new rate is below the effective rate, and returns a typed outcome. The Engine acts on the verdict on the command context, guarded by both queue generations, as a restart of the current track at its position (the `pendingStartPaused` of the launch preserved), and confesses it as `E18`. A pre-admission witness (the modulator's own load at least 1.0 over the first fill EXCLUDING its first 200 ms of warm-up, with the decoder never empty; where no such steady-state figure exists, the fill must also have overrun 1.2 x the 0.5 s fill) steps down at admission by the same arm. An uncertain starvation, or one at the floor with no lower eligible rate, is confessed typed as `E40` (never silent) and the rate is unchanged. So is a certain starvation on a session built under the creed after the live policy has left it (the "policy-left" arm). Confessions are keyed on the SESSION's domain (`PacedStreamingSession.isModulatedDsd`); the cap and the step-down stay keyed on the live policy. Only SUSTAINED starvation is confessed (the ≥ 2.5 s all-starving window); bursty starvation is a known limit. A creed left during the first fill rebuilds the track cold under the live policy at its position (`Step.CreedLeft`), never with the floor's E17. Loop-stability resets are `E19`, independent of the verdict. Every threshold is hand-figured and unmeasured, so the cost thresholds, the step-down incidence and the clip count on real material remain known limits until a device leg measures them.

**Foreign prewarm.** A prewarm whose family no longer matches the launching session's arm is released, the orchestrator is rebuilt cold, and the claim is emptied, so none of its carriers reach a session that did not adopt it. The family can stop matching after a policy flip, or for a modulated payload baked at another rate. The rule is ONE table (`SessionCreationDispatcher.isForeignPrewarm`) applied once in `runLaunch` before the arm dispatch, plus a FLOAT door for an Integer payload the integer arm rejects. A superseded launch releases but builds nothing. A failed rebuild is typed `PrewarmColdBuildFailed` and becomes a clean skip. The adopted path is byte-identical; a live DSD source (the DSD→PCM fallback) is never touched.

**Error codes.** The creed adds `E17` (the modulated stream stalled, a cause-neutral stall voice; a runtime code keyed on `ErrorCode.MODULATED_STALL_MARKER`, and on the admission-floor class `ModulatorUnsustainableAtAdmission`, each checked **before** the E02 "starvation" arm in both humanizer tables), `E18` (the Engine stepped the rate down on a certain cause), `E19` (loop-stability resets), `E40` (starvation the Engine did not step down for: uncertain, at the floor, or on a session whose creed the live policy has since left) and `E41` (a non-finite sample reached the modulator and was replaced with zero; the only arm that reaches the listener, the count in the diagnostics export. The input clamp's clip count raises no error and rides the diagnostics alone), all runtime codes outside the fold-exempt range, so they fold by count; and `E36` (a source the creed cannot carry; inside the fold-exempt track-rejection range E20–E39). All are recorded in `docs/ERROR_CODES.md`. The E36 refusal sentences, its halt recap and the picker words are final (every E36 line carries the shared phrase `ErrorCode.MODULATED_POLICY_PHRASE`, "DSD Modulated policy", which the coordinator's untyped fallback keys on while the typed door `SessionCreationDispatcher.modulatedRefusalErrorCode` keys on the reason alone); the E17-E19 and E40 voice is final (E18 states that the rate the listener selected is kept; E19 and all three E40 arms speak without the modulator's internals; every line composes the creed's name from the one constant `MODULATED_DSD_DISPLAY_NAME`). The creed's name "DSD Modulated" is FROZEN; the modulated laurel axis is the Modulated Wire.

**Override edits act only where the override acts.** Whether an edit of the DSD transport override acts on a session is ONE decision, `dsdOverrideEditActs`, shared by the setter (cancel a pending swap) and the divergence detector (set the structural latch). It compares the EFFECTIVE values (`effectiveDsdTransportOverride`) under every policy. Under Wide, Bit Perfect and the creed both effective values are Auto, so an edit there cycles no transport and cancels no swap; under Source Matching, the one policy that honours the override, any edit acts.

**One policy base per session build.** A session build reads ONE policy, the assembly policy. It is captured once at assembly start: the policy the spec was classified under, or, for a scan-probe spec that carries none, the live policy at that instant. It is carried non-null on the build context and passed to every helper as a required parameter. Every build-arm read resolves to it. The live reads that remain form a closed exempt set, each commented in place and counted by a source scan: the capture, the BASELINE_LOCKED re-classify, the latch compare against live, and the configured-policy publication. The latch clear takes the assembly policy as its classified-under input, so a flip between assembly start and the clear leaves the latch set; this is H7 part 1 as amended. The nullable classified-under policy is kept for the Passage alone, so a scan-probe session stays Passage-ineligible (the scan-probe ineligibility stands unamended).

**The witness of the playing session.** Every UI reader of the policy the playing session was built under asks ONE function, `sessionPolicyOf`, derived on every read and never latched (the Quenched Cog rule). With no render it is null. For a PCM render it is the policy of the session's classification snapshot when that snapshot belongs to the render (domain, rate, depth, channels, payload format), else the published stamp. For a DSD or modulated render it is the published stamp, which is the build's own policy there. The configured policy is read only as the intent (the Whetstone offer, the Wide controls, the mismatch banner) and, while the USB pipeline is not active, as the lock base the DVC switch and the transition heading read (`registry.L12`).

**The Whetstone offer.** The Whetstone is offered iff the next build would pack PCM below 32 bits, and hidden where DSD reaches the DAC as DSD (`annexActive`).
- Under Wide the Wide target's depth decides, and the render is never read.
- Under Source Matching a DSD source with no render is hidden (P-1 (a)), and a decimated render at 32-bit output is not offered (P-1 (b)).
- A render is read as the witness of the next build only when it was built under Source Matching. A render built under another policy is treated as no render, so a DSD source over it is hidden.
- **Strike gates on the full offer:** Strike commits only while the Whetstone is offered and the staged finish differs from the committed one.

### Policy Concordance — one concern across the four USB values

This section is organised by concern, not by component: each row lays one decision across the four USB-engine values, so drift between policies is visible in one place. It is the yardstick for any gate that adds a policy branch or a new `FidelityPolicy` value: the gate updates the row, or adds one, in the same commit. A source-scan pin asserts that every function named in the last column exists, and `FidelityPolicyEnumExhaustivenessTest` turns red on a new value. Only rows that carry a decision are kept; the component sections above hold the narrative. **The wayward pair (`HERETICAL`, `PENITENT`) is not a column:** it forks at the service before the Engine is invoked and is governed by its own doctrine (`charter.PE1`, `charter.PE2`, `audioflinger_surface_allowlist.md`, and the heretical mirror).

**Base** names which policy a decision reads:
- **live**: the policy the Engine holds at the instant of the decision.
- **classified-under**: the policy a session build is captured under: the dispatcher's assembly policy (the spec's classified-under policy, or the live policy captured at assembly start for a scan-probe spec), and the classifier's listener policy.
- **session**: the policy of the session that is playing (the Engine's session policy; in the UI, `sessionPolicyOf`).

Cell words: **never** = forbidden by law; **none** = no effect under this policy (the mechanism does not apply or returns early); **refused** = a typed refusal; **as stored** = the listener's stored setting, untouched.

| Concern | Base | WIDE | SOURCE_MATCHING | BIT_PERFECT | MODULATED_DSD | Deciding function(s) |
|---|---|---|---|---|---|---|
| Engine admission (Foundational) | live (the value asked for) | admitted | admitted | admitted | admitted only on a DAC with an admissible native DSD rate; else refused (F-X (a)) | `applyFidelityPolicy`, `setFidelityPolicy`, `fidelityPolicyRefusalFor` |
| PCM regime ranking (Foundational) | classified-under | signal quality, then bandwidth, then a device-proven rate (a no-op tie-break today, L6) | by the source's format (as Wide when none is known) | by the source's format; none known is refused | never ranks a PCM alternate | `rankWide`, `rankSourceMatching`, `rankBitPerfect` |
| DSD file routing (Foundational) | classified-under | PCM at the Wide pair; never native or DoP (CI-1) | Auto: native, then DoP, then PCM (DoP first when DoP is preferred); Force-DoP: DoP, else PCM, never native; a DoP ceiling: DoP within it, else PCM; Force-PCM: PCM at its named rate | native only; multichannel refused | the creed's own native alternate only; multichannel refused (F-E′ (a)) | `routeWide`, `routeCascade`, `routeBitPerfect`, `routeModulatedDsd` |
| DSD→PCM fallback rate (Foundational) | classified-under | the Wide pair; with no scan baseline, refused | the decimator's intermediate rate when the DAC advertises it, else the highest advertised rate; none advertised, refused; in the classifier's routing a Force-PCM or ceiling override names its own; the DSP-forced fallback (`buildDsdPcmFallbackRegimeCore`) takes no override | as Source Matching (the classifier is fed Source Matching and Bit Perfect is stamped back: the Sealed Heresy) | none (routing refuses first) | `dsdPcmFallbackRate`, `resolveWideOutputPair`, `wideNoBaselineDsdReason`, `selectPcmFallbackRateHz`, `buildDsdPcmFallbackRegimeCore` |
| Effective DSD transport override (Foundational) | classified-under | Auto (stored kept) | the stored override | Auto (stored kept) | Auto (stored kept) | `effectiveDsdTransportOverride`, `honoursDsdTransportOverride` |
| Does an override edit act? (F-I-7 (b)) (Foundational) | live | does not act | acts iff the stored value changes | does not act | does not act | `dsdOverrideEditActs` |
| Structural latch clear (Foundational) | classified-under, compared with live | clears iff the two agree | clears iff the two agree and the live override equals the assembly-start one | clears iff the two agree | clears iff the two agree and the live target rate equals the assembly-start one | `structuralLatchClearable` |
| Software volume (Foundational) | session (the Engine's readers); classified-under (the build's capture) | as stored | as stored | as stored (its sole heresy) | off; the rockers route to hardware volume | `digitalVolumeEffective`, `refusesSoftwareVolume` |
| Processor chain (EQ, convolver, crossfeed, auditory compensation) (Foundational) | classified-under (the build's enablers); session (the lockouts) | as stored | as stored | refused | refused | `refusesProcessorChain`, `maybeOverrideDsdSpecForDsp` |
| Integer bypass (Foundational) | classified-under (the build); live (the prewarm side) | never | never | the layered core; the prewarm admits by the active session's shape; the swap re-checks raw channels | never | `integerBypassEligible`, `integerBypassShapeMatches`, `integerBypassChannelsAdmit`, `monoDupeFanOut`, `prewarmAdmits`, `activeIntegerShape`, `integerSwapChannelsLawful` |
| Program dither (Engine) (Foundational) | classified-under | below 32 bits, the stored finish honoured | below 32 bits, the stored finish honoured | never (I-BP) | none (no PCM packer) | `shouldDitherProgramAudio` |
| Foreign prewarm (Foundational) | classified-under | an Integer, Modulated or DSD-join payload is foreign to the PCM arms | as Wide | a Modulated or DSD-join payload is foreign; an Integer payload is the integer arm's to adopt or reject | an Integer or Float payload, or a Modulated one baked at another rate, is foreign | `isForeignPrewarm`, `releaseForeignPrewarm` |
| Whetstone offered (UI) (Foundational) | live intent, with the session witness | by the Wide target's depth; a DSD source is offered | by a render built under Source Matching; with none, a DSD source is hidden (P-1 (a)); a render under another policy counts as none (see above) | hidden | hidden | `annexActive`, `whetstoneEnabled`, `sessionPolicyOf` |
| Requested output rate (Foundational) | classified-under (read at classify) | the scan baseline, no rate switch; the classifier resolves the Wide pair | the source rate, unless baseline-locked | as Source Matching | as Source Matching; the DSD output rate is the effective modulated rate | `requestedRateFor`, `resolveWideOutputPair`, `effectiveModulatedRate` |
| Wide stereo conform (Foundational) | classified-under (a cold build); session (a swap target) | conformed to the Wide wire (mixed down, or folded to mono on a DAC with no stereo alternate) | none | none | none | `wideStereoConformApplies`, `conformSwapSource`, `coldConformPolicy`, `swapConformPolicy` |
| Wide target re-stamp at commit (Foundational) | live | the published selection takes the Wide target captured for the build | none | none | none | `restampWideOutputTarget` |
| Audio focus, a duckable transient | the published stamp, else live | duck | duck | ignore, unless digital volume is engaged (then duck) | ignore | `onFocusLostTransient`, `currentFidelityPolicy` |
| Passage (crossfade, skip fade) (Foundational) | classified-under, nullable (a scan-probe session has none and is ineligible) | eligible when the session is in the float domain on the reservoir transport, its source and output rates are within the Passage's admission limits, and either a skip-fade length is above zero (it needs no next track) or a crossfade length is above zero with a known outgoing duration and an admitted next track of known id and duration | none | none | none | `PassageEligibility.evaluate` |
| Network transcode refusal (Foundational) | none (no network door reads policy; the Charter XI riders of 2026-09-01 and 2026-11-08) | refused | refused | refused | refused | `declaredTranscodeRefusal`, `headerMimeRefusal` |
| Shuffle arranged by tempo | live | the upcoming part of a shuffle is arranged when a transition or skip length is above zero and USB owns the output | none | none | none | `beatOrderApplies` |

Under HERETICAL, on the AudioTrack float chain, the crossfade applies when its length is above zero, both durations are known and neither track is DST or DSD above DSD128, a skip is blended under the same conditions when the skip length is above zero, and the shuffle is arranged by tempo as under WIDE.

**arch.PC.1 — A call pauses playback under every policy.** A call that arrives while music plays pauses it. An audio-focus loss that is not duckable (a phone or VoIP call, an alarm) pauses playback under every policy, the Heretical and Penitent paths included, and is never ignored: the fidelity policy does not exempt a hard interruption, and music playing through a call is a defect. Only a duckable transient loss (a notification chirp) is governed by the policy row above. The two are told apart by the type of the focus loss, never by telephony state.

**The four meanings of `bitPerfect` (D8) (Foundational).** The float build passes `bitPerfect` as "the session is built under Bit Perfect" (the assembly policy, by name), and so do the prewarm-family rule and the dither decision. The integer, DoP and native-DSD sessions are constructed with the flag set by their domain, and the modulated session with it clear. One flag thus carries four distinct meanings into assembly:
1. **Identity**: the session is a bit-perfect one.
2. **The I-BP posture**: no headroom and no program dither.
3. **Proof**: integrity eligibility for a DSD source decimated under Bit Perfect.
4. **The prewarm family**: an Integer payload is foreign to the PCM chain unless the flag is true.

Each of the four is lawful by name today, because Bit Perfect is the only value that holds them all. **A future posture that shares one of them must not set the flag.** It must be given its own predicate, on the `refusesProcessorChain` pattern; otherwise it inherits all four.

**The third policy door: the "Bit-Perfect" playlist (D9) (Foundational).** A policy is set through three doors:
1. `applyFidelityPolicy`, the service's locked relay and the sole writer of the stored policy, which hands a USB value to the Engine's typed admission.
2. The wayward fork inside that relay, which takes a wayward value to its own path before the Engine is invoked.
3. The "Bit-Perfect" playlist. `startBitPerfectPlayback` sets the Engine's policy to Bit Perfect directly, around the service and without persisting it. The next ordinary `startQueuePlayback` restores the saved policy through the Engine's typed admission; a refusal there is re-aligned through `realignSelectedPolicyToEngine`, and the stored selection is never touched.

The third door is intended. Its override is transient by design, and a gate that adds an admission rule must cover it as well as the relay.

**RULE: a proof reader keys on the domain first (D12) (Foundational).** A reader whose meaning is proof (a bit-perfect badge, a Bypass reel, an integrity claim) decides first on the session's domain or render kind, and only then on the policy. The order matters because of the Sealed Heresy. A Bit Perfect DSD→PCM fallback is classified as Source Matching and stamped back as Bit Perfect. A reader that asked the policy first would call a decimated render bit-perfect. `deriveConsignmentReel` is the model: the DSD and decimated arms come before the Bypass arm.

### Two-Tier Truth Model (Constitutional Amendment) (Foundational)

The engine's diagnostic surface is split into two tiers, unified for classification via a single `ClassificationInputSnapshot`.

**`StructuralTruth`** — session-static fields (captured at session-build, immutable until teardown):
- `pipelineDomain` (FLOAT32 / INTEGER_PASSTHROUGH / DOP / DSD_NATIVE / DSD_MODULATED)
- `fidelityPolicy` (WIDE / SOURCE_MATCHING / BIT_PERFECT / MODULATED_DSD — the USB-engine values)
- `dvcEnabled` — whether DVC is engaged for this session (master switch, NOT the live dB level)
- `dsdTransportOverride` — per-DAC override captured at session-build (FORCER/DETECTOR/CLEARER trichotomy); the EFFECTIVE override, which is Auto under every policy but Source Matching
- **`dspChain: List<DspStage>`** — ordered list of DSP stages wired into this session's signal path.
  `dspChain` is structural in the sense that changes follow the lawful hot-swap path, but it IS
  live-rebuilt mid-session via `recomputeLiveFidelity()` on EQ/Convolver/HeadroomApplier hot-swaps.
  Other `StructuralTruth` fields remain session-static.
- Output sample rate, bit depth, channel count, payload format, USB transport config, resampler config,
  channel transforms, `resampled` flag, DSD cascade geometry fields.

**Rate domains (§TR6(e)).** The DSP chain is split by `HotSwappableResamplerSource` into two rate domains. Pre-resampler operations (source admission, decimator, DSD pipeline) operate in the source domain. Post-resampler processors (the tempered stage, EQ, Crossfeed, AuditoryComp, Convolver) operate in the spec domain (`ctx.spec.sampleRateHz`). Every post-resampler processor MUST be constructed and reconfigured against the spec rate. The field `activeDspProcessingRateHz` carries the spec-domain rate.

**`DynamicTruthSnapshot`** — runtime mutable, reactive:
- EQ row: master enable, bands, preamp, headroom, auto-attenuation, peak gain
- Convolver row: master enable, IR name, taps, partitions, peak gain (the kernel's measured max|H| in dB and the lowest
  frequency where it is reached, the louder channel's on a stereo kernel; a readout that drives nothing), loaded IR source
  rate, active IR rate
- DVC row: live gain dB level (the master enable lives in StructuralTruth)
- Channel Balance row: left dB, right dB
- Resampler row: the filter mode IN FORCE (derived from the wrapper that plays it; the stored preference is an intent, not this row)

**`ClassificationInputSnapshot`** — unified carrier containing both tiers, emitted under the same
engine lock (`classificationInputLock`). Every commit that mutates either sub-tier bumps a monotonic
version stamp and emits a single new snapshot. Authoritative classifiers (the fidelity computer) read
from this single `StateFlow<ClassificationInputSnapshot>` and nothing else — independent reads from
structural and dynamic flows are forbidden (temporal seam risk).

**`structuralConfigStale`** — has two axes only: DVC master enable change (compared as the
EFFECTIVE value, `digitalVolumeEffective`, not the stored toggle) + DSD transport override change
(FORCER/DETECTOR/CLEARER trichotomy). The DSP-state axes
(EQ, Convolver, Channel Balance, volume slider, filter mode) are NOT structural rebuild triggers —
they are live dynamic state. Two further inputs latch it without being DSP-state axes: a fidelity-policy
change (forced) and, only while `MODULATED_DSD` is current, a divergence of the EFFECTIVE target DSD rate
(the stored rate under the Engine-held connection-scoped cap) from the session's captured rate.

The fidelity computer reads from a single `ClassificationInputSnapshot` and iterates
`StructuralTruth.dspChain`, classifying each in-chain stage via the canonical `StageClassification.kt`
table (`diag.F4` Stage Applicability + `diag.F5` Classification Purity). `dsdDecimated`,
`quantized`, `dspActive` and `sessionConvolverEnabled` are not classification inputs.

### Authored Downmix — the design floor

An authored downmix is a fold of a multichannel source to two channels by a matrix the source's maker supplies, as opposed to the Engine's own fixed fold. It lives on the policies other than Bit Perfect. If the Engine ever builds it, these five clauses are its design floor.

- **arch.DM1 — Severity.** The stage is DSP_ACTIVE. Authorship is a provenance axis, orthogonal to severity: it records whose judgment chose the coefficients, not what happened to the samples, and it never lowers the tier. The session badge is DSP Active under Source Matching and Wide, and DSD Modulated under the creed. Under Wide, the Engine's never-clip gain and the maker's coefficients cannot both set the level; the design states which rules.
- **arch.DM2 — Shape.** The stage is a new `DspStage` classified DSP_ACTIVE, with a diagnostics row that tells the authored matrix from the fixed fold. It adds no `RenderFidelity` tier: a new tier would amend `diag.SR4` and `diag.F2`. The stage is an Engine transformation-layer stage, never a decoder option: a decoder-side fold must be unreachable on the Bit Perfect path by structure. The design declares the stage's `charter.C3` phase (a channel-shape transform, phase 0) and adds a row to the concordance table across the four USB values.
- **arch.DM3 — Naming.** The stage's label is "AUTHORED DOWNMIX", a Pipeline Card row label only, never a badge. "Fold" and "Blend" are not used for it: "fold" already labels the Wide fold to mono, and "blend" names the crossfade. "Presentation" (a stereo mix inscribed in the source and selected) and "downmix" (a fold computed at run time) stay separate words.
- **arch.DM4 — Witness floor.** The authored fold carries a stronger witness than an ordinary resample: a published fold specification (exact arithmetic, rounding, saturation) and golden-vector attestation as the mechanism's own seal. Process attestation is confessed as such and never presented as equivalent to a byte CRC. The design states, on record, why selecting an inscribed stereo presentation from the source is not this stage, and whether the source's own integrity check is enforced: the Sealed Witness begins at the decoder's output and witnesses nothing between the file and the decoder.
- **arch.DM5 — Confession.** Any user-facing statement of the stage says that the instructions were the maker's and the bytes are the Engine's, and that the result is never Bit Perfect. It is the stage's own entry in the Codex, never a qualification written into the closure of the paths that reach Bit Perfect. It names the stage, not a badge; it claims only capabilities that ship; and it states how clipping is handled.

### HeadroomApplier — Dynamic Wiring

`HeadroomApplier` is NOT structurally wired — it is stripped and re-added dynamically
via `recomputeLiveFidelity()` based on the runtime condition `!dspRefused && eqProcessorProvider() == null` (`dspRefused` = `policy.refusesProcessorChain()` — BIT_PERFECT or the creed). Only `recomputeLiveFidelity` and the `DspChainManager` hot-swap gates read the policy of the published regime selection (`PlaybackEngine.currentFidelityPolicy()`); the per-chunk assembler below still reads its session-captured `bitPerfect`.

- **Canonical −2 dB attenuation** applies when EQ is absent (LOSSLESS_PROCESSING tier).
  When EQ is active (DSP_ACTIVE tier), EQ owns all pre-EQ gain; HeadroomApplier is
  removed from `dspChain` to prevent double-attenuation (the tuning mutex).
  **Scoped exception:** the tempered stage's per-track `H_t` is
  not pre-EQ gain in that sense. It is the stage's own room for its own lift, never above the file's own peak, and it
  runs with the HeadroomApplier or the EQ alike (arch.DSP.1(d)).
- **The tempered stage** is the seventh hot-managed stage: stripped and re-added with the EQ group, first of it
  (TEMPERED → EQ → Crossfeed → AuditoryComp → Convolver), while the stage the listener hears runs a tempered
  resolution (`DspChainManager.temperedStageActive`, written from the publisher's display change) and the policy
  admits the chain.
- **Dual-anchor scheme for `recomputeLiveFidelity()`:** EQ and Convolver anchor on
  `RESAMPLER_IRON_FURNACE OR PCM_PACKER_*` to preserve SessionFactory's positional ordering.
  HEADROOM_APPLIER anchors only on `PCM_PACKER_*` (a later anchor point, after EQ/Conv).
- **Per-chunk runtime derivation** in `FloatPayloadAssembler.assembleChunk`: the condition
  `!bitPerfect && eqProcessorProvider() == null` (`bitPerfect` is the flag the assembler captured
  at session build, `FloatPayloadAssembler.bitPerfect` — not the live posture predicate; the creed
  builds no float-assembler session) is evaluated per chunk, with a single
  `eqProcessorSnapshot` local cached for TOCTOU safety. Transitions use a **20ms linear ramp**
  (per-frame interpolation) to avoid audible clicks. Mid-ramp target reversals restart from
  current interpolation position toward the new target — no overshoot. BP sessions short-circuit
  the entire block at zero runtime cost.
- `PipelineCardRowsState.headroomApplierActive` — live field projected from
  `snap.structural.dspChain.contains(HEADROOM_APPLIER)`. Pipeline card HEADROOM row visibility
  is gated on this live field (not on the static `pcmRender.headroomDb`).

### Resampler Filter Modes

The code identifiers `RESAMPLER_IRON_FURNACE` and `IronFurnaceDynamicState` keep the former name knowingly; the rename is of the doctrine and the Codex only.

Four user-selectable filter modes, persisted to DataStore (the enum NAME), displayed in the pipeline card.
The stored selection is applied at session build (fit-first against the memory ceiling, see the HWSS section); a
mid-session change passes through the one named live-apply protocol of arch.DSP.1(a) and no other.

The four are four DESIGNS OF ONE CASCADE KERNEL (`resampler_cascade`; one kernel for every ordered pair of rates):
a sharp FFT overlap-save lowpass stage designed to the pair's lower Nyquist, a short exact-rational polyphase stage for
the pair's ratio, and symmetric halfband stages for octave steps, composed per pair by a closed-form placement rule that
lives in C++ (the generator `tools/resampler_filter_design.py` is the oracle whose rows pin that rule; it emits no
coefficient tables). The sampling phase comes from an exact integer accumulator, so every output interval is true. Every
stage is synthesised at create from its parameters, in the double domain, with the resampler's own deterministic sin/cos;
the arithmetic is never contracted and byte-pinned host ≡ device ≡ scalar ≡ vector and all four modes are witnessed bit-identical between host and device on the golden vectors (0 ulp). Input and output are interleaved float32 with double accumulation. The kernel takes at most
128 frames per stage call, writes at most the room it is given and queues the rest in a fixed ring, flushes a finite tail
and then 0, trims its leading delay at create, reset and seek, and delivers exactly ceil(n · P / Q) output frames for n
input frames after flush.

| Mode | Phase | What the Engine holds it to (measured against libsoxr VHQ at the 24-bit word) |
|------|-------|------------------------------------------------------------------------------------------------------|
| **MATHEMATICAL** (default) | Linear | Every measured cell, passband and phase included; the lowpass stage's passband edge is 0.96 of the pair's lower Nyquist |
| **BRICKWALL** | Linear | The same cells; the same cascade with every stage placed from the sharper 0.98 passband edge |
| **MINIMUM_PHASE** | Minimum | Stopband, images, alias and the distortion-and-noise family; passband and phase are DECLARED by `describe`, not matched |
| **APODIZING** | Minimum | The same four cells; a relaxed passband edge and its droop declared by `describe` |

The minimum-phase modes are the minimum-phase transforms of the cascade's stages (a cascade of minimum-phase stages is
minimum phase across rate changes). The transform is cepstral; its magnitude floor is set per stage from that stage's own built
stopband ENERGY, on top of the Engine's own arithmetic noise at the output (the F_hi rule, `resampler_minphase.h`), because a floor taken from the stopband's peak fills its nulls above the band's RMS and
raises what folds into the audio band. Parity claims are mode- and pair-qualified: the 17 standard rates
{8, 11.025, 12, 16, 22.05, 24, 32, 44.1, 48, 88.2, 96, 176.4, 192, 352.8, 384, 705.6, 768 kHz}, in every ordered pair, are
the set the claims bind; any other admitted pair is built by the same rule and carries no parity claim. Where
a measured cell is not at parity the surfaces say so. No figure about the resampler is a constant of this document, of a
Kotlin source or of a label: every figure a session runs at — the stage list (kind, p/q, rates, taps, block, per-phase taps,
cut, beta, delay), the total group delay and block latency in source frames, the table and working-set bytes, the passband
edge, and, for every mode, the measured passband ripple, −3 dB point and phase deviation (declared; a pair not measured says so) — is the native handle-less `describe(src, tgt, mode[, channels])` of the kernel that is built, "as built" (L4). The
memory ceilings (32 MB of steady-state working set per handle in every mode; for the minimum-phase modes, also a separate
48 MB ceiling on the build peak the cepstral transform holds at create)
are the sole refusal ground: a pair beyond either is
refused at admission, before runtime (charter I.2), through the existing skip code E23 — and only when neither the preference
nor MATHEMATICAL fits the pair, since admission is fit-first (the preference is tried, then MATHEMATICAL, and no other mode). No claim above is an audibility claim: stopband
and error figures are measured residues stated at the output word.

**The yardstick is strict.** Each measured filter cell meets or beats
libsoxr VHQ's raw figure at every pair of S, with no tolerance band; the signal cells are read paired against the ideal on one
stimulus and judged on the signed difference, a cell counting as worse only beyond the measured resolution of the reader (the
frozen record `tools/resampler_bench/baseline/strict_iplusp.json`). Every residual cell where the Engine trails is named and
ruled in a known issue, never left to a
band; the polyphase stages whose stopband peak falls short of design are named, as a declared deviation, in
`tools/resampler_bench/baseline/poly_peak_accepted.json`. The claim binds the PCM resampler only; the PCM→DSD path uses the
Shaped Bit oversampler.

## Track Transition — Prewarm and the Drain-Swap

Every gapless transition in the Engine is a source swap inside one running stream. Session
Creation above forecloses the alternative: the coordinator accepts `SessionCreated` only in STARTING,
so a second session can never stand beside a running one. The USB endpoint stays open, the pacing
loop never stops, and the next track's bytes follow the last track's bytes through the same seam.
The mechanism is told here once; its law is the Transition Charter (T1–T11) at the repository root
and the Queue Charter's §TR6, and its three guards are detailed under the Queue Layer above.

- **Arm.** `PrewarmController` arms when the remaining time on the current track falls below a
  threshold: `PREWARM_THRESHOLD_MS = 2000` for a local or SAF next track,
  `PREWARM_THRESHOLD_NETWORK_MS = 8000` for an HTTP(S) one (`PrewarmController`: `PREWARM_THRESHOLD_MS`, `PREWARM_THRESHOLD_NETWORK_MS`, `prewarmThresholdMsFor`).
  All five domains prewarm; the payload is one of the seven `SessionPayload` shapes listed under
  Prewarm Payloads.
- **Stage.** The prewarmed payload is staged in `QueueEventBridge.activePrewarmedPayload`, an
  atomic reference with one owner: queue writers swap it, and the dispatcher's only access is
  `claimPrewarmPayload()` (`QueueEventBridge`). The swappable seam for the running domain
  is handed the pending source through `prepareSwap(expectedGeneration, generationFn,
  onStaleGenDiscard)` (`SwappablePcmSource.prepareSwap`); the same API exists on `SwappableByteSource`
  and `SwappableDsdByteSource`, and the DSD→PCM path rides `SwappablePcmSource` wrapping its
  decimator pipeline.
- **Commit at the drain.** The swap itself happens on the pacing thread, inside the seam's own read:
  when the current source is drained to end-of-stream, `tryCommitPending()`
  (`SwappablePcmSource.tryCommitPending`) checks the generation (the preventive guard, §TR6(a)(i)), swaps
  `current` to the pending source, and fires `onSwapCommitted`. No gap: the next read returns the
  new track's first frames.
- **Phase A, causal** — the bridge's `commitCallback` runs in that
  callback: the source advance, the active URI, the prewarm fields and the
  session description, as one indivisible block, with the ledger count raised. The ReplayGain
  normalization staging, the `PendingTransition` push and the boundary marker are placed at the audible
  boundary — in the callback when no float resampler is in the path, otherwise at the exact output index
  where the incoming track's first frame is emitted (the resampler's look-ahead lies between the commit and
  that index). The reactive guard (§TR6(a)(ii)) re-reads the
  generation after the lock is released and dispatches stop and snapshot if it moved. The
  commit's queue hold re-checks the cancellation epoch and then the generation before it advances the pointer.
- **Phase B, display** — `applyBoundaryTransition(PendingTransition)` (`QueueEventBridge`)
  lands when the audible boundary is reached, not when the producer committed two seconds earlier:
  track offset, duration, `queueSessionGeneration` and `currentTrackGeneration` written as a pair
  (T14 Obligation #0b), scrobble, snapshot, transition event, and the source metadata the display
  reads. `PendingTransition.displayCommands` carries Phase A's return commands across. A modulated
  commit also republishes the per-track modulator facts with the source in one atomic update
  (`updateModulatedTrackMetadata(source, modulatedSpec)`: the wire is track-independent, the chain is
  not); a T14 modulated cut does the same. The republish holds iff variant, tier and eligibility are
  swap-invariant (`diag.T1(a)`).
- **Three riders on the same CAS.** `_drainSwapPending` (`PacedStreamingSession`) is set by
  the bridge when a drain is in flight and consumed by `compareAndSet(true, false)` at the two
  drain-wait sites. The consumption resets the starvation clock (§SC4): `lastSuccessfulReadNanos = System.nanoTime()`
  and `starvationAccumulatedNs = 0` are reset as a paired operation, so a deep reservoir's drain-wait (up to 30+
  seconds) never counts against the new source's starvation timeout; it
  bumps the Sealed Witness generation through `bumpIntegrityGeneration()` with the byte-granular
  straddle split (§TR6(c)); and it clears the emission-complete flag so §TR6 observers see the
  boundary.
- **The T14 cut, the same seam used for a rate change.** When the next track changes the source
  rate under SOURCE_MATCHING or WIDE within one regime, `_t14Request` is taken on the pacing thread
  (`performT14Rite`): flush, then `swapSource`, then
  `resamplerRef.reconfigure(newSourceRateHz, keepOutgoingTail = false)` on `HotSwappableResamplerSource` in the same
  instant (T14(b) atomic unit), with per-stream bit-order truth rebinding for DSD between
  the flush and the swap. A cut has no join: the flush has purged the old track's bytes, and `reconfigure` DISCARDS the
  outgoing kernel's look-ahead, the queued tail and any pending boundary action (at an unchanged rate it resets the kept
  kernel as a seek does), so the new track's audio begins at its own first sample. The kernel the cut installs is a
  finished staged next-rate kernel when one exists for that rate, else it is built inside the unit (a user skip has no
  prewarm window of its own), bounded as the HWSS section states. A same-regime cut carries
  none of the blind settle dwells. The
  `armT14 / disarmT14` generation pair on every swappable (`SwappablePcmSource.armT14` / `disarmT14`) keeps a
  cancelled prior-generation coroutine's `finally` from clobbering a successor's arm. After a T14
  success the engine thread recomputes live fidelity and pushes the resampler configuration (assembled from
  the built kernel's `describe`) to diagnostics; the heretical lane carries its own `HotSwappableResamplerSource` twin.
- **What never happens.** No second session, no transport re-open, no SET_INTERFACE, no silence
  gap at the boundary. A transition that needs a different regime (PCM to DSD, a rate the DAC
  cannot take in this alt setting) is not a drain-swap: it is a session end and a new creation,
  with the dwells and the witnesses that entails.
## The Sealed Witness — Pipeline Integrity Attestation (Foundational)

The Sealed Witness is the Engine's chain-of-custody proof: the Kotlin payload assembler's output
is hashed at the assembler, the URB buffer is hashed in native immediately before it is handed to
the kernel, and the two digests are compared at matched byte positions. It attests the pipeline,
not the ear — a VERIFIED verdict says no stage between the assembler's output and the URB buffer
changed a byte. The kernel, the host controller, the cable and the DAC are outside the witness.
It is the mechanism behind the integrity row of the pipeline card and the `[INTEGRITY]` section of
the diagnostics export.

- **Eligible sessions** (`SessionFactory.createSession`, `createIntegerSession`, `createDsdNativeSession`; mirrored at
  `PacedStreamingSession.integrityEligibleFor`): `INTEGER_PASSTHROUGH`, `DSD_NATIVE`, and `FLOAT32` only under
  BIT_PERFECT with a DSD source (the decimation path);
  `DOP` and `DSD_MODULATED` are never eligible (a modulated stream is the Engine's own product, not file bytes).
  Ordinary float sessions are not attested: there the transform (EQ, resampler, convolver) is the
  point, and the fidelity tier already says so. `integrityEligible` gates every native CRC block.
- **Two taps bracketing `ApplyGain`** (the worker call is `ApplyGainAcrossPendingNorm`, which may call `ApplyGain` twice on the sub-ranges of one chunk; the taps and their `hash_offset`/`hash_bytes` window are unchanged)**.** The *source* CRC32 is computed in Kotlin by the payload
  assembler over its own output bytes — `IntegerPayloadAssembler` (post-`formatInto`, equal to
  reservoir content), `FloatPayloadAssembler` (post-pack), `DsdNativePayloadAssembler`
  (pre-reversal; a *reconciled* CRC models the DSF bit-reversal or channel transpose so the
  comparison is against what native should have received). The *transport* CRC32 is accumulated by
  the native worker post-gain, over the URB buffer (`slot->buffer`) immediately before it is handed
  to the kernel (zlib `crc32`). A submit the kernel refuses was hashed but not sent; it is counted
  by `g_diag_submit_failures` and its error recorded in `g_last_error`. The dormant STRATEGY_INLINE path is not hashed.
  Under DVC the two legitimately diverge; that divergence is classified, not hidden.
- **The ledger.** `IntegrityLedger` is a ring of `(generation, cumulativeBytes, crc, reconciledCrc?)`
  entries appended per Kotlin chunk. The checkpoint interval is the chunk size in bytes
  (`framesPerChunk × bytesPerFrame`), session-static. The native worker splits its transport hash at
  those same byte boundaries and publishes a checkpoint snapshot — `{checkpointCrc, checkpointBytes,
  L crc, R crc, snapshotGeneration}` — under a single-writer seqlock. `buildIntegrity()` (`PacedStreamingSession.kt`) looks the
  Kotlin entry up at `(generationForLedgerLookup, checkpointBytes)` and compares.
- **Two generation counters, by design.** `g_integrity_live_generation` is bumped the instant a seek
  or drain-swap commits (pacing thread); `g_integrity_snapshot_generation` is the generation the
  worker stamped into its checkpoint at the same seqlocked instant as the checkpoint's bytes and CRCs.
  They diverge during the reset transient, and only the snapshot generation may key a ledger lookup.
- **Arming and reset.** `nativeArmIntegrityCrcs()` sets a watermark at the cumulative bytes written
  once the pre-roll silence has been submitted, so silence is never hashed. The arm, the flush and the
  bump all set the watermark in the same real drain units as the one drain cursor; the witness keeps
  no cursor of its own. `FlushReservoir` resets
  both sides on seek; `BumpIntegrityGenerationOnly()` resets at the drain-swap with the byte-granular
  straddle split described under §TR6(c) in the Queue Layer, applied symmetrically to both taps so the
  pre-gain and post-gain hashes always cover identical bytes. The
  flush-versus-hash window spans the URB slot allocation and copy; a reset landing inside it lets
  one stale chunk into the just-zeroed running accumulators; any checkpoint it reaches carries the old
  generation's stamp, which the generation-keyed ledger lookup refuses (no false MISMATCH), and the
  worker's next generation check resets.
- **Mono-on-stereo sessions**: per-channel L/R CRCs are stride-picked
  post-gain from the URB buffer, in the same block and window as the transport CRC; the Kotlin source CRC hashes a *modeled padded per-channel reference* (the
  upstream mono bytes run through the pipeline's own formatter with a one-channel spec) so the
  comparison is independent of the duplication wrap. The digest carries `channelDupeMatch`.
- **Verdict** (`IntegrityDigest.deriveIntegrityStatus`): **VERIFIED** — source equals checkpoint;
  **ALTERED** — they differ and DVC is on (gain plus TPDF dither after the reservoir is the expected
  cause, not corruption); **MISMATCH** — they differ and DVC is off (pipeline corruption);
  **UNVERIFIABLE** — no comparable pair; structurally unreachable for every DSD shape the Engine
  ingests, retained as a forward guard.
- **Surfaces.** `RenderPipelineCard` integrity row — warm amber for VERIFIED and ALTERED (shared
  intentionally: ALTERED is an expected divergence), red for MISMATCH, neutral grey for
  UNVERIFIABLE; opening the panel drives the Verifiable Chain laurel. `DiagnosticsTextExporter`
  writes the `[INTEGRITY]` section with a null-stable schema. The Codex carries the entry.
- Charter §XI.1: a source's account of its own bytes
  is not a fidelity witness — the Sealed Witness is the Engine's account of its own, measured.

## Thread Priority Hierarchy
- Pacing loop: -19 (URGENT_AUDIO) — USB deadline
- Native transport worker: -19 (C++ setpriority) — URB submit/reap
- All producers: -18 — ring buffer fill
- Everything else: 0 (DEFAULT)

## USB Transport
- `NativeUsbByteSink` → JNI → `usb_iso_transport.cpp` (USBDEVFS_SUBMITURB)
- `DescriptorScanner` — UAC1/UAC2 parsing, GET_RANGE, AC dedup, bcdUSB speed-class
- `UsbIsoMath` — packet geometry, chunk alignment, speed-class-aware packetRateHz
- `DeviceQuirkRegistry` — O(1) per-device behavioral profiles
- `TransportConfig` — static config settled at session assembly (Law T4)

### USB Feedback — Decode by Arrival, Discovery Under a Readback Gate, Sticky Trust
Applies only to ASYNC endpoints — the feedback drain is inactive for any other
sync type (`InitFeedbackDrainLocked`, `usb_iso_transport.cpp`). The drain has two readings: an explicit feedback
endpoint (clauses 1 to 5: the decode, discovery and width gate), and the device's capture stream when the playback alt has
no feedback endpoint of its own (clause 6).
1. **Decode by arrival.** Each feedback URB requests the descriptor / speed-class width (the kernel rejects an
   over-long isochronous packet with `-EMSGSIZE`, so the host cannot over-request); `ProcessFeedbackSampleLocked`
   (`usb_iso_transport.cpp`) decodes by what ARRIVED through the pure `DecodeFeedbackSample`: 4 bytes = 16.16 × 8000,
   3 bytes = 10.14 × 1000. `actual == 0` is an empty reap; any other length is a delivery fault (diagnostic counter
   only; the anomaly streak and convergence are not touched). The gate is on the arrived length, never on a
   decoded value, so a literal zero payload still reaches the band test as a value fault.
2. **Interpretation discovery.** A device may report the right clock in the wrong units (×2^k).
   `DiscoverFeedbackShift` tries octave shifts k ∈ [−`kMaxShift`, +`kMaxShift`] (5), k = 0 first, for the
   candidate nearest nominal inside [0.75, 1.5] × nominal (mainline `sound/usb/endpoint.c`'s window); the lock is
   PROVISIONAL — until trust is earned, any band rejection returns the state to UNDISCOVERED (a bare re-arm), and a
   re-lock on a DIFFERENT shift purges both the convergence credit and the EMA seed (`g_convergence_shift`
   provenance, kept apart from the live `g_feedback_shift`). Discovery fixes the reading; it never widens acceptance.
3. **Readback gate (fail closed).** Discovery runs only when an INDEPENDENT rate witness exists:
   `PacedStreamingSession.computeFeedbackDiscoveryPermitted` = `clockReadbackRateHz != null &&
   clockReadbackRateHz == requested`, crossing JNI as the `feedbackDiscoveryPermitted` parameter of
   `nativeOpenIsoOutput` and read natively as `== 1` (the open's last parameter is `answeringPermitted`, read the
   same way). A shift chosen because it lands nearest nominal is an inference, and it must never be the sole
   basis of the Clock Proof `FEEDBACK_MATCH` label (`ClockProofEvaluator`).
4. **Typed state.** `FeedbackDiscoveryState` (`audio/TransportDiagnostics.kt`: `NOT_PERMITTED` / `UNDISCOVERED` /
   `LOCKED`) is decoded once at the sink boundary by `fromNative`; any other native value — including 3 — fails
   closed to `NOT_PERMITTED`. Diagnostics are exported and rendered by NAME.
5. **Trust is a one-way latch (sticky-band).** `kConvergenceThreshold` (64) in-band samples
   earn trust; thereafter it is never dropped for the life of the transport open, and a trusted out-of-band sample
   updates the anomaly counter and holds the last smoothed value. Before trust, only a run of
   `kTrustLossThreshold` (16) consecutive anomalies zeroes convergence progress; sparse anomalies below it do not
   (so a steadily noisy pipe can still converge).
6. **The drain's second reading: the capture stream.** A UAC2 playback alt that is asynchronous and declares no
   feedback endpoint can be answered by the device's capture stream (USB 2.0 §5.12.4.3, implicit feedback data;
   `AnsweringWitness` on the `DescriptorProfile`).
   - *Resolution and arming.* The session resolves the capture alt once, at the capture claim
     (`captureAltFor`: the profile carries a source and the capacity rule holds a window at the open's rate) and hands
     it to the sink only when the capture interface was claimed; every failure leaves today's sizing. Native checks the
     whole capture description (the arming bit, an IN endpoint, a frame size, a packet of at least one frame and at
     most 3072 bytes), allocates the capture slots, then selects the capture alt (one attempt, no retry; a refusal
     other than `EINVAL` is followed by one best-effort alt 0): the mode is armed exactly when the alt is selected.
   - *The rate.* The same drain slots then point at the capture endpoint: 16 ms URBs (128 packets at high speed bInterval 1, 16
     at full speed). A reaped capture URB yields ONE rate, formed from packet lengths alone (good packets only: status
     0 and a whole number of frames; fewer than half good is a delivery fault; sampling starts at the first window in
     which every packet is good and non-empty), which first passes the capture source's own band, in frames per window (the good packets must carry
     `sample_rate * good_packets / packet_rate` frames within one frame plus 0.1%, the clock error of the host and the
     device crystal at +-500 ppm each; a window outside it is a counted fault with no sample, the start window
     included), then enters the same `ApplyFeedbackRateLocked` band, smoothing,
     convergence and trust body as an explicit sample, the smoothing seeded at the nominal rate. The octave discovery
     and the width gate never apply; the discovery state is forced to `NOT_PERMITTED`; the sizer code is unchanged. The
     capture payload is never read.
   - *Refusal and teardown.* A refused capture submit disarms the mode for the rest of the open (the trust state
     is reset and sizing returns to the nominal rate). Teardown discards the capture URBs and sets the capture alt to 0
     after the playback alt 0. At a normal close the existing reap loops and `TeardownFeedbackDrainLocked` then free
     each reaped slot and retain any the kernel has not returned; at the partial-open cleanup nothing is reaped, every
     submitted capture slot is retained with its buffer and the terminal fd close reclaims it, as for explicit feedback
     at that site.
   - *Diagnostics.* Diagnostics index 37 reports the cause (0 off, 1 armed, 2 alt refused,
     3 allocation failed, 4 submit refused); Clock Proof's `FEEDBACK_MATCH` is withheld for it. A session without an
     answering source runs exactly the explicit reading.
7. **Proof.** `TestHarness_FeedFeedbackSample` calls the real `ProcessFeedbackSampleLocked` DIRECT (gtest target
   `usb_iso_integrity_tests`, runnable on the emulator via adb); every new diagnostics index owes a native-WRITE proof
   (`TestHarness_FillDiagnosticsArray`), since no JVM pin can show the native side fills a slot.

### USB Sample-Rate Request — The SET_CUR Readback Witness
USB Audio 1.0 §5.2.3.2.3.1: a device that cannot honour a requested
rate rounds it and "will report the rounded setting when queried." The readback is the device's REPORT; a successful
SET_CUR transfer reports only an outcome, never a value.
- **Readback after the settle, judged as a series (UAC1).** `Uac1StreamConfigurator` (D0-set endpoints) always
  issues SET_CUR, sleeps the settle (`postSetCurDelayOverrideMs ?: quirkProfile.postSetCurDelayMs`), then reads
  GET_CUR on a wall-clock budget (`SetCurWitness.READ_SERIES_BUDGET_MS` 500 ms, interval 25 ms; the iteration cap is
  never the primary bound). Pure rules in `engine/session/SetCurWitness.kt`: `seriesStep` / `deadlineVerdict` —
  a plausible mismatch before any match is "not yet committed"; a mismatch after a match,
  or as the last report at the deadline, is a refusal; two consecutive informative matches are `Verified`; no
  plausible value at all is `UnverifiedAccept` — the Engine proceeds and SAYS SO.
- **Plausibility, not membership.** `UsbIsoMath.isInformativeReadback` (`audio/UsbIsoMath.kt`): `0 < v ≤
  RATE_CEILING_HZ` (the top of the Engine's own rate-admission band). Null, zero, negative or above-ceiling is
  ABSENCE — non-fatal on BOTH UAC paths, logged and never published. No device tables, no "near enough".
- **Three truthful refusals.** `SetCurRefusalKind` — `NO_RESPONSE` (the failed transfer blocked to ~its timeout:
  an inference from elapsed time, `NO_RESPONSE_ELAPSED_FLOOR_MS` 900), `TRANSFER_REFUSED`, `REPORTED_DIFFERENT_RATE`.
  The configurator THROWS NOTHING: it returns the verdict in-band so `PacedStreamingSession` writes the record once,
  then throws a kind-marked message; both humanizers (`PlaybackCoordinator.humanizeRawError`,
  `SessionCreationDispatcher`) decode it through the one `engine/SetCurRefusalCopy` (E06 stays the code; none of the
  three summaries names a downstream DAC — the addressed device may be a bridge).
- **Declared UAC2 asymmetry.** UAC2 keeps ONE readback with no re-read series (no loop inside the AC funnel,
  INV-K′) and populates no `SetCurWitness`; its throw sites can mark only `[refused]` or `[reported-different-rate]`.
  Whether to read at all is the per-device `ClockReadbackSupport` quirk (`PROBE` / `SKIP`,
  `audio/device/DeviceQuirkProfile.kt`; default `PROBE`, and no registry profile sets `SKIP` today).
- **The record outlives its session.** The dossier is exported AFTER an E06 has ended the session, so
  `SessionLifecycleManager` appends the terminal `SetCurWitness` to `PlaybackDiagnostics.setCurWitnessHistory`
  (bounded, preserved by `resetSession()`, exported as `[SETCUR_WITNESS_HISTORY]`).

### Blind Settle Dwells — The Measured Idle
- Three blind dwells sit on every NON-gapless session open (cold tap; tap or skip across a regime change;
  regime-break auto-advance). A same-regime cut (T14) and a drain-swap carry none.
- **Post-SET_INTERFACE settle.** `kAltIdleSettleMs` = 50 ms (`usb_iso_transport.cpp`), applied after every
  SET_INTERFACE alt 0 — at close and after the forced alt-0 bounce at open — the Linux `QUIRK_FLAG_IFACE_DELAY`
  precedent, for a UAC2 dongle that latches the wrong word width when alt N follows alt 0 too fast. The dwell after
  SET_INTERFACE alt N is `PlaybackStateStore.DEFAULT_POST_SET_INTERFACE_DELAY_MS` = 150 ms, the
  Kotlin value being the source of truth passed down JNI. In answering mode the capture interface's alt select
  (one attempt, never retried) sits before this dwell, so the dwell covers it; the capture interface is set to alt 0
  at close, straight after the playback alt 0 and before any reap.
- **Pre-open settle.** `PacedStreamingSession.PRE_OPEN_SETTLE_MS` = 60 ms, ONE symmetric value for every
  start, not split by incoming subslot size or direction.

## Sanctum Identity Persistence — Stable-Anchor Recovery

Sanctum (`sanctum_events`, append-only listening ledger) keys its Refrain on **volatile
by-value library identities**: `albumId` (synthetic hash of folded tag strings), `artistId`
(`normalizeArtistId` fold, `data/sanctum/SanctumLaurelReducers.kt`), `songId` (MediaStore
`_ID` / filesystem synthetic). Any event that re-keys one of these — a retag, a rebuild, a
MediaStore re-index, an archive restore onto a new device — strands the historical rows on the
old id and splits the Refrain. The general cure
is a named pattern, not a per-axis fix.

**Stable-anchor recovery — two halves:**
1. **Write-time stable-anchor stamp.** At event close the writer stamps a durable descriptor
   beside the volatile id (`albumDisplayName` / `albumDisplayArtist`, written by `SanctumWriter`;
   the `SanctumEventEntity` KDoc states the purpose — *survive a future identity re-key*). The stamp is an **additive nullable column**, lawful under
   the Sanctum-inviolate rule (no frozen-row rewrite; precedent `MIGRATION_27_28`).
2. **Read-time live-anchor remap, merge-before-limit.** At Refrain read the stored (possibly
   stale) id is resolved to the CURRENT id by matching the stamped anchor against live library
   rows, in one hop, merging BEFORE any top-N cut (`SanctumViewModel.computeAlbumRefrain`,
   `SanctumEventDao`).

**Rule (law):** never persist a second volatile-id mirror to "track transitions" — derive
old→current from live truth at read. A transition log fails device-restore (the new device
never witnessed the old ids) and imposes a bookkeeping covenant on every future re-keying;
the anchor imposes nothing. Frozen Sanctum keys are **never re-keyed in place**; the recovery is
read-side derivation, not a rewrite.

**Axis state:** album and song — both recovered (stamp + remap shipped; song axis stamps
`songFingerprint` from `fingerprintOf(title, artist, durationMs)`, the same primitive
`LogicalSongDao.rebuildMemberships` keys `logical_song` on; the read-side resolver drops on
`matchCount != 1` and picks by `MAX(startTs)` recency, never string/numeric MAX). Both axes
recompute via one shared `refrainState` flow that unions the event ticker with
`membershipCountFlow`, so a rebuilt library (or an archive restore + rescan) re-resolves
without waiting for a new event. Artist — content-keyed at write, so rebuilds/moves cannot
re-key it; it fails safe (null-drop, never misattribute), no anchor built.

**Declared coverage limits (uniform across both axes):** anchors id churn (rebuild, MediaStore
re-index, file move, archive restore), NOT retag — a retag changes the stamped anchor text
itself, and the pre-retag rows resolve as accepted loss. Annal-only restore (files absent from
the new device) recovers nothing. Cross-device extractor delta crossing the 30ms duration bucket
(`Fingerprinter`) silently drops. All residuals are drop-not-misattribute.

**Stricter sibling specialization — the loudness store:** `loudness_measurements` (`data/loudness/`) instantiates this pattern with a
FORMAT-DISCRIMINATED anchor (fingerprint + bitDepth + sampleRate + mimeType + fileSize) because
its payload is per-FILE truth (measured LUFS), not per-group attribution — a dedup-level
collision that is harmless for the Refrain would apply a wrong gain there. It also deliberately
exceeds the retag coverage limit above via a tiered cascade: a fileSize-only anchor delta
(metadata-only retag; tag-block churn, audio stream untouched) is accepted as same-content with
a re-verify flag, rather than resolved as loss. Title/artist retags still orphan
(drop-not-misattribute preserved). This is a documented specialization, not a
revision of the general pattern's limits, which stand as declared for the Sanctum axes.

**arch.SCH.1 — Schema versions bump at release tags only.** The database schema version changes only at a release. Within an unreleased development cycle a schema change amends the pending next-release migration body and its schema file in place and declares no new version. Before declaring any version bump, check whether the current version has shipped (a release tag or a Play release). If it has not, amend the pending migration in place. If it has, one new version covers the whole development cycle and later changes in that cycle amend it. A pending migration body is amended in place even when an earlier change already settled it: provenance lives in version control, not in frozen bodies.

## Now Playing Verse (lyrics)

*(Local-only: no lyric source touches the network.)* A UI subsystem, outside the engine's signal domains.
- **Carriers.** `data/lyrics/Lyrics.kt`: `LyricCarrier` (`SIDECAR_LRC`, `ID3_SYLT`, `ID3_USLT`, `VORBIS_LYRICS`,
  `VORBIS_UNSYNCEDLYRICS`, `MP4_LYR`, `APE_LYRICS`) tags every `LyricCandidate`, whose text is kept VERBATIM
  (`normalizeTagText` would strip the newlines a verse is made of). Decoders append candidates and never choose;
  `LyricAssembly.rank` (exhaustive `when`, no `else` — a new carrier fails to compile until placed) orders them,
  sidecar first, and `LyricAssembly.assemble` builds one `LyricRead` (an alternate exists only across the
  sidecar-versus-embedded split).
- **Structural classification.** `LrcParser`: `Lyrics.Synced` iff at least two distinct effective times, else
  `Unsynced`; never judged against the track's duration, and unreadable timing is shown static, never refused.
  `[offset:]` rides `Synced.offsetMs` and is never folded into the lines. A line-per-unit `SYLT` is read as lines
  (`SyltLines.join`).
- **Sidecar-first read.** `data/lyrics/SidecarLrc.kt` finds the sibling `<stem>.lrc` beside a SAF or MediaStore row
  as a tri-state `SidecarLrcResult` (`Found` / `Absent` / `Undetermined`; `Undetermined` fails closed and does not
  claim that no sidecar exists), read under a 256 KiB cap. Decoding follows the Engine's one charset chain — strict
  Unicode, then `LegacyCjkSniff` (Shift_JIS / EUC-KR / GB18030 / Big5 by bounded script scoring; the sidecar
  ONLY), then Windows-1252. `LibrarySyncManager.readLyricCandidatesForSong` returns
  `LyricReadAnswer(read, settled)`; only a settled answer is ever cached.
- **Screen seam.** `ui/verse/VerseModel.kt` `VerseFeed` is the one interface the band reads;
  `ui/screens/NowPlayingVerseFeed.kt` is its production implementer (one read per displayed `trackKey`, fired only
  while the transport controls are hidden, refused for network tracks — `VerseCarrierRead.decide`,
  `ui/verse/VerseCarrier.kt`).
- **Seek display hoist**. `SeekDisplayState` (`ui/screens/SeekDisplayState.kt`) lives at screen level
  (`NowPlayingScreen`), not inside `ElegantSlider`, so the verse reads what the bar shows. Gesture handlers (plus one stamp of the seek target in ms at dispatch) are its only writers; the verse
  reads through `SeekDisplayReader`, which omits the slider's composition-time release clause. On that record
  `VerseSeekHold` (`ui/screens/VerseSeekHold.kt`) follows a live scrub and holds a seek's target against the
  transiently-zero engine position (the USB generation-coherence window) until the engine speaks — no timer, so the
  verse never glides to line 0 and back.
- **The band** (`ui/verse/`). `VerseBand`: one centred `LazyColumn` — tracked with distance-based alpha when
  synced, at rest when unsynced. `VerseReducer`: the pause / dwell / await-line / glide-back transition table as a
  pure function; `VerseMachine`: its shell, owning the two injectable timers. `VerseHost` (`VerseOverlay`) seats the
  band in the footprint the hidden controls vacate, as a LATER SIBLING of the pointer-swallow Box (a child would
  receive only consumed events) — Geometric Canon Amendment VII. `VerseControls` (toggle and source swap) and
  `VerseTuning` (the one home of every figure) complete it.
- **Choice survival.** `PlaybackViewModel.isVerseShown` (single writer `toggleVerseShown`) outlives the
  controls, the track, the overlay and the screen, and ends with the process.
- **Debug harness.** `VerseHarness`, `VerseFixtures` and `VerseDebugConfig` (`HARNESS = BuildConfig.DEBUG && false`) sit
  in main source behind a structural gate, so a release carries none of them and no build flavour is needed.

## The Luminous Ring — the native-to-UI sample channel

*(The first native-to-UI sample channel: the next tap copies this canon.)* One native
library (`luminous_ring.h` / `.cpp`) is shared by every producer; a Kotlin facade outside `ui/` reads it. The ring
carries what a route handed over, reduced for display, and makes no fidelity claim.
- **Shape.** A process-lifetime static ring of fixed 64-byte entries (`kFormatVersion` = 2, `kRingCapacity` = 16384:
  2.048 s of points at 8000 points/s), a presentation record (the route's heard-position estimate), an owner token, an
  epoch and a reader lease. ONE ENTRY IS ONE DRAWN POINT (0.125 ms = the 21 ms screen span / 168 points). The entry
  carries: route; epoch; the content stamp in the producer's own domain; the frame count; per channel min and max;
  the ADDITIVE sums sum x^2 (L, R) and sum ((L-R)/2)^2, plus the zero-crossing count of the mid, so a consumer forms
  exact RMS, side RMS (the stereo width) and zero-crossing rate (the brightness proxy) over any window by summing
  entries; the full-scale flags and count; and the DSD fields (mode, sub-slice count, word width; per-channel density
  min/max in the min/max words, no full-scale flag). Sums are accumulated in double inside the point and rounded once
  to float32 (relative error ~6e-8; no overflow at 768 kHz, 96 frames per point). The format is FIXED WHOLE, the DSD
  fields included: the layout is never reopened.
- **Invariants.**
  1. *Never freed.* `Ring::Global()` is a leaked singleton, so no reader can hold a dangling buffer.
  2. *Read-only.* A tap never writes the audio buffer it reads. It sits after gain and before the wire on the USB
     route and before Android's volume on the Android routes (stated, not hidden: the same master can draw smaller
     on USB under DVC).
  3. *Real-time safe.* No allocation, lock, syscall (the monotonic clock is a vDSO read) or JVM call on a real-time
     thread. Disarmed, a producer pays one relaxed load and a predicted branch.
  4. *Single producer by owner token,* taken at the FIRST `start()` of a sink (never at `open()`: a sink opened
     for the petition and dropped must not displace a live session) and released at close. Lifecycle order is not
     trusted, so a later take DISPLACES the earlier owner (its taps become no-ops; the taker waits, bounded to
     ~2 ms, for an in-flight stale tap to leave). Residual: a stale tap that outlasts that wait can tear ONE
     display entry, display only. Displacement is restricted to display channels: an audio-path buffer must
     never copy it. Three producer threads exist: the ISO worker, the AAudio callback, the AudioTrack pacing
     thread.
  5. *Epochs.* An epoch marks a stamp-domain discontinuity or discarded content. It is bumped at ownership take-over
     (transport open / sink swap), at release, at AudioTrack recreate (the new track's frame domain restarts), on
     (re)arm after a lease lapse, and at the USB reservoir flush. A producer drops its open partial slice
     when the epoch moves; one copy holds exactly one epoch and a reader never draws across one, so content
     discarded and never heard is never shown.
  6. *Fixed time span, exact.* A point spans `kSliceMicros` (125 us) at every rate; a fractional accumulator (grid
     boundary `floor(k * rate * kSliceMicros / 1e6)`) keeps it exact at every rate. A point folds ~6 frames at 48k and
     48 at 384k: hi-res folds into the same point and is never drawn finer. A point cut short by a gap or an epoch is
     emitted marked partial and carries its true frame count.
  7. *Full scale is exact.* An integer code at `+(2^(n-1)-1)` or `-2^(n-1)`, *n* the EFFECTIVE depth (not the
     container width; MSB- or LSB-justified); a float sample at `|x| >= 1.0`.
  8. *Lease.* The reader's copy renews a 500 ms lease and arms the producer; with no read for that long the producer
     disarms itself by compare-exchange (a reader that refreshed meanwhile wins). The call that ARMS copies zero
     entries and reports no presentation (no stale backlog); the producer's next tap opens a new epoch.
     A reader `reset()` makes its next successful poll a DISCARD that delivers the same: no entries, no presentation,
     the cursor taken to the head the call observed. A surface entering on a ring that is already armed therefore
     starts as freshly as on a cold one.
     Presentation publishing and timestamp reads are gated on the ring being armed.
  9. *Seqlock reader in C++.* `copySince(seq, directBuffer)` does the per-entry seqlock read natively and copies
     into a Kotlin-owned direct buffer (Kotlin has no acquire semantics on a `ByteBuffer` at minSdk 29). A lapped or
     torn entry is dropped, never half-read.
  10. *Placement is the reader's.* The route publishes a heard-position estimate (the true presentation timestamp
      from `AudioTrack.getTimestamp` / `AAudioStream_getTimestamp`; the playback head or `getFramesRead()` until the
      first timestamp and where none exists); the Kotlin reader keeps a monotonic content clock slewed toward it,
      never stepping back except at an epoch. The producer LATCHES on timestamps per epoch: after the first accepted
      timestamp a failed read while playing publishes nothing, and a pause publishes the last timestamp
      extrapolated to the pause moment (clamped to frames written), never the head. A timestamp that predates
      the latest play()/start() or runs backward in its epoch is rejected. Publishing is capped at 20 ms (50 Hz);
      the reader extrapolates a stale estimate for at most 1 s, then holds.
      USB publishes the kind WIRE: the wire cursor of completed URBs, directly and unlatched (see the USB
      producer); it leads the heard sound by the DAC's internal latency, which no descriptor declares.
- **Layering.** The reader (`audio/luminous/LuminousRingReader`, `audio/NativeLuminousBridge`) lives outside `ui/`
  and is exposed through the view model. It is ONE reader, polled by one surface at a time, chosen by the player
  level: the stage in LUMINOUS; outside it, the Player Visualizer's band behind the standalone player's content,
  centred on its seekbar, only while its Display toggle is on. Each
  surface owns its own `LuminousFeed`, history, light and trail ring and resets the reader on entry; the ring is armed while either is
  viewed. Heretical code imports no `audio.*`: its producer side is its own bridge,
  `heretical/native/NativeLuminousBridge` (mirroring `NativeConvolverBridge`), and the AAudio tap lives inside the
  native sink. B10 ownership row: `BUFFER_INGRESS_CHARTER.md`.
- **Producers.** AAudio: inside `dataCallback`, counting CONSUMED frames only (zero-fill excluded). AudioTrack: inside
  `HereticalAudioTrackSink`'s concrete write methods, counting ACCEPTED frames only; `ENCODING_DSD` likewise in
  `HereticalDsdAudioTrackSink` (its AudioTrack counters are bit-clock frames, divided by 8 into the byte-frame
  stamp domain).
- **The USB producer.** One `Producer` per transport session, owned by the ISO worker: its token is taken at
  TRANSPORT OPEN (before the worker thread starts) and released at close (after it is joined, `ResetTransportLocked`;
  also on a failed thread creation), so the reducer is single-threaded. The tap reads `packet_buffer` immediately
  after gain / DVC (`ApplyGainAcrossPendingNorm`) and BEFORE the post-gain transport CRC, outside every
  `hash_this_chunk` block, so it runs on every session (EQ and float included). It reads that buffer and nothing else
  and touches no integrity atomic. The witness claim, as built: on an integrity-eligible, unity-gain session the
  witness proves the tap read-only (the transport and checkpoint CRCs are computed after the tap has read the
  bytes, the source CRC before it, so an alteration would turn VERIFIED into MISMATCH); on a non-eligible session
  (Wide, EQ), and under DVC or normalisation, it proves nothing. Precedent rule for any later reader placed between
  the source CRC and the transport CRC: it may only be const-typed (read-only on the buffer), it must be
  unconditioned on integrity eligibility, and it must not widen the flush-versus-hash window beyond its baseline (from `ReadFromReservoir` through the URB slot allocation and copy to the transport hash). The stamp is CONTENT
  frames: the drain cursor `g_cumulative_drained_bytes` divided by bytes per frame (the channel WORD for DSD). That
  cursor is written only by `ReadFromReservoir`, by `FlushReservoir` (re-based to the old value) and at open/close,
  so it continues across the gapless drain swap and a Passage withdrawal; silence drains nothing and advances no
  stamp. Epoch sites for USB: transport open (take), release, lease re-arm and the reservoir
  flush (`nativeFlushReservoir`, bumped under `g_transport_mutex`, which the worker holds from
  `ReadFromReservoir` through the tap, so a pre-flush chunk in hand is tapped in the old epoch). The drain swap
  discards nothing and is NOT an epoch. Payload: the container is the subslot; the effective depth and
  justification come from the same encoded shift the gain stage uses; DoP and native DSD are named by the pipeline
  domain; the tap is refused (fail soft, logged) unless the wire frame is exactly container x channels, DoP rides a
  3-byte subslot and native DSD a 4-byte one. Placement: the worker is the only presentation writer; it publishes
  the existing wire cursor `g_cumulative_deployed_source_bytes` (source bytes of COMPLETED URBs, the same domain)
  at <= 50 Hz, lease-gated, directly (no latch: WIRE has no timestamp/head fallback to arbitrate and the worker is a
  real-time thread), with kind `kPresentationWire`. WIRE leads the heard sound by the DAC's internal latency, which
  no descriptor declares. Playing is reported as: not paused, not seeking, and source bytes in flight
  (`g_inflight_source_bytes` > 0); a pause, seek or starved silence therefore holds the reader's clock.
- **DSD density.** One reducer for all three framings: native USB (raw, 4 bytes = 32 bits per channel
  word), DoP (DOP_24: data in bytes 0-1 = 16 bits, marker in byte 2, stripped), and `ENCODING_DSD` (1 byte =
  8 bits). Words fill a density WINDOW that is a fixed time: 32 bit-periods at the DSD64 rate of the stream's family
  (44.1k family 2.8224 MHz, 48k family 3.072 MHz), i.e. `32 * (bitRate / dsd64Rate) / bitsPerWord` whole words
  (native `2^k`, DoP `2*2^k`, byte `4*2^k` at DSD64 * `2^k`); a rate that is not a power-of-two multiple of a family
  DSD64 rate refuses the tap. Windows tile the stamp domain from 0 and reset at an epoch. A window's density
  `p = popcount / (bits * words)` is `x = 2p - 1` in [-1, 1] (popcount is bit-order invariant); the value drawn for a
  good closed window is the 1-2-1 weighting `(x[n-2] + 2 x[n-1] + x[n]) / 4` of it and its two predecessors (constant
  density draws exactly `2p - 1`). The weighting history is cleared at an epoch, at a start or gap (`AlignWindow`) and
  at a voided window, so nothing is weighted or zero-crossing-counted across them; after a clear a missing predecessor
  takes the earliest available window. The weighting is a fixed time as well, so the envelope
  is the same at every DSD rate and framing ("no hi-res looks finer"). A point (0.125 ms in the channel-word
  domain) stores the per-channel min and max of the drawn value over the windows that CLOSE inside it, and sums weighted
  by window words, so its span is the accepted frames of those windows and the consumer's RMS is the density's. The
  mode bits name the framing; `kDsdMeta` carries the window count (about 11) and the data bytes per word. DSD has NO
  full-scale flag. A DoP frame with a bad, mismatched or out-of-phase marker is counted and its window voided (never
  drawn; the point is marked partial); nothing is invented. Read-only and off the bit-perfect path.

## Peripheral Surfaces

### Silent Petition — Play's In-App Review Card
Not engine-core, and the Engine asks nothing: Google Play
shows its own card, once.
- **Threshold.** `SilentPetitionGate.hasCrossed` (`petition/SilentPetition.kt`) — a pure predicate in the shape of
  `AuguryThresholdGate`: one hour (3 600 000 ms) of cumulative AUDIBLE playback, the Sanctum's
  `sumAllAudibleDurationMsUnion`, counted from this version's baseline and re-read on each Sanctum change tick.
- **Baseline store.** `persistence/SilentPetitionStore.kt`: its own DataStore file `silent_petition_prefs` holding the
  petitioned flag and a write-once baseline; an unreadable store reads as petitioned (fail closed). It is excluded from
  backup and device transfer (`backup_rules.xml`, `data_extraction_rules.xml`) because the Sanctum it is baselined
  against does not travel.
- **Launch discipline.** `SilentPetition.install` (one line, in `MainActivity`) evaluates on every RESUMED entry
  and nothing below it. A process-static latch is claimed at the launch decision and released on every pre-launch
  failure; `launchReviewFlow` is called only while still RESUMED, its Task is not awaited and nothing is read back
  (Google's rules: no prompt before it, no overlay, no call-to-action as trigger).
- **Flag after launch.** The petitioned flag commits AFTER the launch call, non-cancellably: a death
  between the two leaves it unset and the card is re-asked next process — never-swallowed outranks never-twice.

## Governing Doctrine (Foundational)
Law lives in `Doctrine/` unless a path says otherwise.
- `charter.md` — Foundational engine charter (Law I.1: build for truth)
- `laws_compendium.md` — compiled index of every named law across the charter and its sub-charters, in current operative form; the source for law citations
- `diagnostic_surface_charter.md` — Observability doctrine: engine state observability, snapshot tiers, truth surfaces
- `queue_charter.md` — Queue layer (Fifth Amendment: §TR6 Drain-Swap)
- `threading_charter.md` — Engine thread contract: main-thread and off-main duties, named-thread binding (tc.Th*)
- `library_charter.md` — Library layer: playlist persistence, Library view dedup, resolver fallthrough (L1–L3)
- `jni_fd_ownership_charter.md` — file-descriptor ownership across the JNI bridge (jni.fd*)
- `geometric_canon.md` — portrait-invariant adaptive sizing across all screens (`VoxDimensions`; geometric.*)
- `ui_canonical_registry.md` — component canon for the visible surface (registry.*)
- `test_attestation_charter.md` — TA1-TA3 attestation on every test authored on or after 2026-04-29
- `audioflinger_surface_allowlist.md` — enumerated AudioFlinger-adjacent imports under `charter.PE1`
- `bounded_egress_paths.md` — the ratified application-layer network egress paths; a new path needs an amendment
- `BUFFER_INGRESS_CHARTER.md` — Ring buffers, producers, starvation, seek, ownership (B1-B12)
- `TRANSITION_CHARTER.md` — Track transitions, prewarm lifecycle, drain-swap (T1-T11)
