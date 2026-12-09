---
name: Diagnostic Surface Sub-Charter
description: Governing doctrine for engine state observability — snapshot tiers, data model laws, threading contracts, consumer contracts, acceptance criteria. Laws P1-P4, T1-T5, D1-D6, SR1-SR6, F1-F5, Th1-Th5, Dev1-Dev3, Tr1-Tr4, U1-U3, C1-C3, E1-E3.
type: project
---

## SUB-CHARTER — The Diagnostic Surface of Vox Machina Secundus
### Governing Doctrine for Engine State Observability (Amended and Consolidated)

**Law tier:** Open to amendment, except clauses marked Foundational

### PREAMBLE

Governs design, implementation, and evolution of the diagnostic surface. The engine already possesses accurate knowledge of its own state. The diagnostic surface makes existing knowledge observable, structured, and truthful.

Four guaranteed properties: **Authority** (engine is sole publisher), **Structure** (snapshot taxonomy prevents sprawl), **Semantics** (names represent meaning), **Discipline** (consumers observe, never reconstruct).

---

### I. PURPOSE

- **P1** — Single purpose: make engine state observable without consumers acquiring engine internals.
- **P2** — Two consumers (debug + UI), one surface. Not bifurcated.
- **P3** — Engine publishes, consumers observe. No direct component queries. No parallel state machines.
- **P4** (Foundational) — No fabrication. Unknown = null. Absent > fabricated.

### II. SNAPSHOT TAXONOMY

- **T1 — Static**: established at session open, with two internal sub-tiers. A future maintainer reading only the lead sentence must still see the bullet structure below.

  **(a) Structural sub-tier:**
  - Fixed for the session.
  - May be updated only via a formally lawful session mutation path declared by the engine architecture. Today three such paths exist:
    - **Hot-swap of an in-chain DSP stage** — a transactional commit under engine lock, never an ad-hoc mutation.
    - **Inter-track transition windows** — at cold-start entry (`executeQueueStartTrack`), T14 immediate-cut entry (`executeQueueImmediateCutSwap`), and stop-session entry (`executeQueueStopSession`), `source` and `render` MAY be nulled by `EngineDiagnosticsPublisher.clearSourceRenderForTransition()` / `clearSourceForTransition()`. The clear represents "absent ground truth during the transition window" and is coherent with §P4 (Unknown = null; Absent > fabricated): when the published value would be a lie about what is playing *now*, null is the only honest report. Per the same P4 framing, the stop-session sub-case is a clean instance of the same "genuinely-absent" principle, not a third mutation path.
    - **Per-track republish of the modulated render (R1)** — at the audible boundary (Phase B `applyBoundaryTransition`) and at a T14 modulated cut, a modulated commit republishes the per-track modulator facts WITH the source in one atomic update (`EngineDiagnosticsPublisher.updateModulatedTrackMetadata`). Invariant: **Phase-B republish of per-track facts is lawful iff variant, tier and eligibility are swap-invariant** (a modulated-to-modulated swap keeps the creed's variant, the tier and the integrity eligibility; the wire is track-independent, the chain is not). A swap that changes variant, tier or eligibility is a regime break and takes the cold path, never this republish.
  - Contains: SourceMetadata; RenderMetadata structural fields; DeviceDiagnostics; ResamplerConfiguration (the built kernel's native `describe`, "as built": the ordered stage list, the total group delay and block latency in source frames, the exact ratio, the build-peak bytes, the FIR span, and the RUNNING filter mode — never a constant; republished when the kernel is replaced, a lawful hot-swap path below); `StructuralTruth` (fidelityPolicy, dsdTransportOverride, dvcEnabled, dspChain).

  **(b) Dynamic sub-tier:**
  - Reactive: per-stage `StateFlow`s for UI consumers; no rebuild on change.
  - Updated whenever user-controlled DSP state changes via hot-swap or live read.
  - Contains: `DynamicTruth` (EQ row, Convolver row, DVC dB, Channel Balance, resampler filter mode).

  **(c) Classifier input contract:**
  - RenderFidelity is no longer a Static field — it is computed reactively per amended `diag.F1` from `ClassificationInputSnapshot`, the unified atomic composition of (a) and (b) mandated by amended `diag.T5(b)`.
  - Hot-swap commits update structural and dynamic state under the SAME engine lock and emit a SINGLE new `ClassificationInputSnapshot`. There is no cross-sub-tier temporal seam.
- **T2 — Periodic**: 100ms cadence during streaming (named constant). Contains: TransportDiagnostics, PacingDiagnostics, DecoderDiagnostics.
  - **Confession companion — the clip counts.** `PlaybackDiagnostics.clipCounts` (`SessionClipCounts`) is a per-session, per-site count of the samples clamped at the clamp sites a resampled signal can reach: engine lane — the HeadroomApplier float clamp and the PcmPacker integer clamp; heretical lane — the HereticalPcmPacker and HereticalPcmSource integer clamps; native — the five subslot arms of the digital volume control, folded in from `TransportDiagnostics.dvcClampCount` (JNI index `DIAG_DVC_CLAMP_COUNT`). One count definition governs every site: a sample is counted when the clamp's out-of-range arm was taken for it (after gain, after any dither that precedes the clamp). The companion is published in the same atomic assembly as the periodic tier (T5(a)), so it is coherent with the transport reading it folds in; it is session-scoped (a fresh `SessionClipLedger` attached at session start; cleared by `resetSession()`). It is a read-only DETECTOR on clamps that already existed (each clamp is a FORCER and none depends on its count): COUNT-ONLY — no limiter, no level change, no output-bit change, no `EngineError`, no error code. It is NOT a member of any tier's contents and NOT an input to `ClassificationInputSnapshot`, hence never to `diag.F1`, `F2`, `F4` or `F5`: a nonzero count does not move LOSSLESS_PROCESSING or any badge. It is a confession, not a tier. T4 is not breached: it holds no Static value and sits in no Static snapshot. Its consumers are the diagnostics surfaces and the export (`[CLIPPING]`, under `diag.X1`).
- **T3 — Event-driven**: State transitions only. Contains: CoordinatorSnapshot, WorkflowSnapshot, ScannerResult, `setCurWitnessHistory` (process-lifetime; appended once at each session's terminal snapshot — `diag.U1`, 2026-10-13).
- **T4 — Tiers do not collapse**: Static fields never in periodic snapshots. No mega-snapshot. Within the Static tier, the structural and dynamic sub-tiers are independently published to UI consumers; consumers may subscribe to one without forcing recomposition of the other. The two sub-tiers do not collapse into one another either — structural fields never appear in dynamic flows, and dynamic state is never captured into structural snapshots. Independent publication to UI is permitted; independent consumption by authoritative classifiers (the fidelity computer) is forbidden per amended `diag.T5`.
- **T5 — Snapshot atomicity**: Any snapshot consumed by an authoritative classifier must be assembled from a coherent composed aggregate, never from independent flows that may publish out of order. **(a) Periodic tier:** snapshots assembled as coherent structure before publication. Independent StateFlow updates for transport/pacing/decoder forbidden (temporal tearing). **(b) Static tier classification input (added by Constitutional Amendment):** the engine internally owns a single `ClassificationInputSnapshot` that composes BOTH the structural sub-tier (StructuralTruth in its entirety) AND the dynamic sub-tier (DynamicTruth in its entirety) under one monotonic version stamp. Every commit that mutates either sub-tier — whether a structural hot-swap, a per-stage dynamic update, or a hot-swap that touches both atomically — bumps the version, builds a new `ClassificationInputSnapshot` under the engine lock, and emits it on a single `StateFlow<ClassificationInputSnapshot>`. Authoritative classifiers (the fidelity computer in particular) read from THIS single flow and nothing else — never from `structuralTruth.value` and `dynamicTruth.composed.value` as two independent reads, because that pattern would re-introduce the cross-sub-tier temporal seam this clause exists to forbid. UI consumers may still subscribe to per-stage flows and the structural flow as projections, since UI is non-authoritative.

### III. DATA MODEL DOCTRINE

- **D1 — Fields named for meaning, not origin**: `codec` not `extractorMimeType`, `outputSampleRateHz` not `codecOutputSampleRate`.
- **D2 — Nullable for absent/meaningless**: `bitDepth: Int?` null for lossy codecs. Never fabricated from output encoding.
- **D3 — Enum types for classified states**: `RenderFidelity` not `renderMode: String`.
- **D4 — Classifications computed by engine**: No consumer re-evaluates conditions.
- **D5 — No duplicate fields across tiers**.
- **D6 — Units in field names**: `driftNs`, `durationMs`, `sampleRateHz`.

### IV. SOURCE AND RENDER METADATA

- **SR1** (Foundational) — Source (file contents) and Render (DAC delivery) are orthogonal truths, never conflated.
- **SR2** — SourceMetadata: codec, codecClass, sampleRateHz, bitDepth?, channelCount, durationMs?, decoderPath, bitrateKbps?, sampleEncoding? (source truth: the live decoder's integer/float witness for WAV, WavPack and AIFF, null when unwitnessed).
- **SR3** — RenderMetadata: outputSampleRateHz, outputBitDepth, outputChannelCount, payloadFormat, resamplerMode?, resampleRatio?, channelTransforms, headroomDb?, dspActive, fidelity. `resamplerMode` and `resampleRatio` name the algorithm class and the exact rate ratio only: no figure about the resampler (stage list, taps, phases, window, passband, stopband, delay, bytes) is carried by RenderMetadata or by any constant — each is the native `describe` of the kernel that is built, carried by `ResamplerConfiguration` (T1(a)) (L4, P4)
- **SR4** (Foundational) — RenderFidelity: BIT_PERFECT / DIGITALLY_ATTENUATED / LOSSLESS_PROCESSING / LOSSLESS_PROCESSING_ATT / DSP_ACTIVE / DSP_ACTIVE_ATT / DSD_MODULATED (seventh tier, the modulated-DSD creed's render, see `diag.F2`; enum, engine-computed reactively per amended `diag.F1`). DIGITALLY_ATTENUATED is structurally unreachable under the sharpened quantization doctrine but remains a defined slot.
- **SR5** (Foundational) — Bit depth fabrication forbidden. Null for lossy codecs.
- **SR6** (Foundational) — Marketing quality labels forbidden ("Hi-Res", "Studio Quality", etc.).
- **SR7** — The negotiated Bluetooth codec (name, sample rate, bit depth, channel mode) is not surfaced. The platform gives a Google Play app no supported way to read it: the accessors are system-reserved and need a privileged permission that Play distribution cannot grant. The Engine does not reach them by bypassing the hidden-API restrictions, and it never forces a codec. Bluetooth is not a bit-perfect route: the Engine neither drives its transport nor performs its encode. This is reopened only if a field cohort asks, and then only at the honest ceiling: a best-effort readout that fails closed, showing "codec unknown" the moment it cannot verify, never a guess.

### V. FIDELITY CLASSIFICATION

- **F1** (Foundational) — Computed reactively as a **brutally pure** function of a single `ClassificationInputSnapshot` (which contains both StructuralTruth and DynamicTruth under one version stamp per amended `diag.T5(b)`). The fidelity computer's signature is `compute(input: ClassificationInputSnapshot): RenderFidelity`. Recomputes whenever the snapshot version changes. The previous formulation 'computed once at pipeline assembly time' is superseded — the badge is live, has no cached truth, and therefore cannot go stale. See also new `diag.F5` (Classification Purity). **Brutal purity discipline:** no cached badge state, no retained `sessionEqActive` / `sessionConvolverEnabled` / analogous classification flags anywhere in the engine, no UI-side condition evaluation, no 'helpful' reconstruction from mixed sources. **Specifically forbidden as classification inputs:** any flag, field, or derived value not contained in `ClassificationInputSnapshot` — including legacy `dsdDecimated` threading, residual `quantized` flags, pipeline-card-derived indicators, and any `dspActive` shortcut. The migration stage MUST audit and migrate every such input into either StructuralTruth or DynamicTruth, or eliminate it as a classification input entirely. Otherwise the old corruption returns under a new name. This is consistent with `diag.C1`/`C2` (consumers observe and project, never reclassify).
- **F2** (Foundational) — Algorithm: classification of `ClassificationInputSnapshot` into one of seven tiers — BIT_PERFECT, DIGITALLY_ATTENUATED, LOSSLESS_PROCESSING, LOSSLESS_PROCESSING_ATT, DSP_ACTIVE, DSP_ACTIVE_ATT, DSD_MODULATED. **The fidelity computer iterates `input.structural.dspChain` per new `diag.F4` (Stage Applicability) and calls `StageClassification.classify(stage)` for each in-chain stage**; stages absent from `dspChain` are ignored entirely. **Aggregation:** DSP_ACTIVE > LOSSLESS_PROCESSING > BIT_PERFECT — any in-chain stage classified as DSP_ACTIVE promotes the chain to DSP_ACTIVE; otherwise any LOSSLESS_PROCESSING stage promotes it to LOSSLESS_PROCESSING; otherwise BIT_PERFECT. **Precedence:** DSD_MODULATED is decided first, from the chain stage `PCM_TO_DSD_MODULATION` in `input.structural.dspChain`, before that aggregation (otherwise the lawful downmix stage would demote a modulated render to DSP_ACTIVE). The `_ATT` suffix is added orthogonally when `input.structural.dvcEnabled` is true. **Mere instantiation = DSP is active** (long-standing rule): master-enable state for a DSP stage is projected into chain membership at hot-swap commit time per the lawful mutation path of amended `diag.T1`. A stage's presence in `dspChain` IS the active signal; stage-in-chain ⟺ stage-active. The classifier is therefore a strictly pure function of `StructuralTruth` and NEVER reads the dynamic sub-tier — `input.dynamic` travels in `ClassificationInputSnapshot` solely for atomic UI publication per amended `diag.T5(b)` and is explicitly out of scope for classification. This is a stronger form of `diag.F5` (Classification Purity) than a per-stage dynamic read would permit and forecloses the regression where a developer could reintroduce the two-read pattern by consulting `dynamic.<stage>.masterEnabled`. EQ live-but-inert (master enable on, no bands moved) is DSP_ACTIVE — the chain presence is the gate, not a 'did anything change' predicate. **Canonical authority:** Stage classification is sourced from the engine's canonical classification table — `audio/diagnostics/StageClassification.kt`, named and pinned as the single source of truth, created before the migration stage begins. Design documents and Codex Machina entries (notably Entry XXI) must mirror, not redefine, that table. Any divergence between code and Codex is a doctrinal bug to be repaired in the code's favor unless the Codex amendment is itself the change's purpose.
- **F3** (Foundational) — BIT_PERFECT is reachable today via integer bypass (format-matched session, no DVC, no DSP active in dspChain) and via DSD Native (raw 1-bit PDM to RAW_DATA alt). The 'aspirational today' language is retired. WIDE policy never reaches BIT_PERFECT because the float pipeline always carries at least one in-chain LP-or-higher stage: HeadroomApplier is dynamically present when EQ is absent (−2 dB safety-net, LOSSLESS_PROCESSING), and EQUALIZER is present when EQ is enabled (DSP_ACTIVE). HeadroomApplier chain membership is live-managed: `PlaybackEngine.recomputeLiveFidelity()` rebuilds `dspChain` on every EQ hot-swap, strip/re-adding HEADROOM_APPLIER symmetrically with EQUALIZER and CONVOLVER. SOURCE_MATCHING and BIT_PERFECT policies omit both HeadroomApplier and EQUALIZER when format match permits, enabling BIT_PERFECT eligibility.
- **F4** (Foundational) — Stage Applicability: A stage contributes to fidelity if and only if it is present in `StructuralTruth.dspChain`. `DynamicTruth` may only influence stages already present in `dspChain`; it cannot imply stage existence or activate a stage that is not structurally in-chain. The fidelity computer iterates `dspChain` and ignores any dynamic state for stages absent from it. This forecloses the regression class where global DSP state (e.g. EQ enabled in user preferences) could be falsely classified as active in a session whose structural pipeline does not contain the stage (e.g. an integer-bypass session under BIT_PERFECT, where EQ is gated off at the UI layer and absent from `dspChain`).
- **F5** (Foundational) — Classification Purity: RenderFidelity is a pure function of `ClassificationInputSnapshot`, evaluated from a coherent atomic snapshot per amended `diag.T5(b)`. The fidelity computer reads from exactly one source — the engine-owned `StateFlow<ClassificationInputSnapshot>` — and from nothing else. No cached badge state. No retained classification flags anywhere in the engine (no `sessionEqActive`, `sessionConvolverEnabled`, residual `quantized`, legacy `dspActive` shortcut, `dsdDecimated` thread-local, or analogous). No UI-side condition evaluation. No 'helpful' reconstruction from mixed sources. Any input that is not in `ClassificationInputSnapshot` is forbidden as a classification input. The migration stage of the Constitutional Amendment audits and migrates every existing non-snapshot classification input into `StructuralTruth` or `DynamicTruth`, or eliminates it as a classification input. This law and `diag.F4` together close the door on the entire stale-axis bug class that motivated the amendment.

### VI. THREADING CONTRACT

- **Th1** — Static: session setup thread. Periodic: session pacing thread. Event-driven: coordinator event thread.
- **Th2** — StateFlow is publication mechanism. No polling, no direct callbacks.
- **Th3** — Coordinator threading declared: all `onEvent()` calls from single thread. Closes F2. *Scope note: `diag.Th3` governs the `onEvent()` dispatch surface only. The coordinator's full public-method surface is multi-thread-entry-with-`@Synchronized`, governed by `threading_charter.md tc.Th5`.*
- **Th4** — Snapshot assembly does not block. Reads already-computed values.
- **Th5** — Periodic atomicity is session loop's responsibility. Atomic assembly pattern mandatory.

### VII. DEVICE DIAGNOSTICS

- **Dev1** — Scanner truth only. Every field traces to real descriptor byte or control transfer.
- **Dev2** — Fallback truth labeled: `clockRangeQuerySucceeded` distinguishes device-reported vs fallback rates.
- **Dev3** — vendorId/productId populated at scan time. Enables future device intelligence.

DeviceDiagnostics fields: vendorId, productId, deviceName, audioSpecVersion, altSettingCount, chosenAltSetting, endpointAddress, feedbackEndpointAddress, captureEndpointAddress, syncType, clockRangeQuerySucceeded, setCurSucceeded, discoveredSampleRates, scanLog.

Per descriptor profile, one further line, printed only when the profile carries an answering witness (a UAC2 alt with an asynchronous OUT data endpoint and no feedback endpoint): `Answering source: iface N, EP 0xNN, bInterval N, alts [a:bytes/bpf, ...]`, or `Answering source: none (FUNCTION|PARTNER|INTERVAL)` naming the first unmet descriptor condition. Descriptor truth only: no device identity read, no control transfer. The transport section carries the mode's cause, `answeringCause` (native diagnostics index 37 as a code: 0 off or no source, 1 armed, 2 capture alt select refused or capture description incomplete, 3 capture slots not allocated, 4 a capture submit refused and the mode disarmed for the rest of the open; plus two Kotlin-side refusals shown while native reports off: the capacity rule found no capture alt that holds the rate, or the capture interface claim was refused), and `feedbackSourceCapture`, which is true exactly when the cause is armed: the drain reads the device's capture stream, and `feedbackRateHz`, `feedbackTrusted` and the other feedback fields describe that stream's rate. The Advanced Diagnostics screen then shows Feedback Rate, Trust, FB Deviation and FB Anomalies, names the capture endpoint on the Feedback EP line, and omits FB Format.

### VIII. TRANSPORT DIAGNOSTICS

- **Tr1** — Structured JNI `long[]` array replaces string protocol. Closes Wound 9.
- **Tr2** — Index constants single source of truth. Kotlin validates array size.
- **Tr3** — Error strings remain separate (`nativeGetLastError()`).
- **Tr4** — JNI diagnostics not consumer APIs. Internal to NativeUsbByteSink.

37 runtime indices (`UsbIsoJniBridge.DIAG_ARRAY_LENGTH`; static fields moved to TransportConfig per Law T4). This charter keeps NO hand-kept list of them: per `Tr2` the `UsbIsoJniBridge.DIAG_*` constants (mirrored by `usb_iso_transport.cpp` `kDiag*`) are the single source of truth for every index and its meaning, and the array grows by APPEND ONLY, never renumbered. The two newest, named for their role here: DIAG_PACKET_CLAMP_COUNT (a packet-length clamp, not a sample clamp) and DIAG_DVC_CLAMP_COUNT (the samples the digital volume control saturated, all five arms). Both clamp counters are DETECTORS (`Tr4` unchanged: internal to NativeUsbByteSink; the clip counts reach consumers only through `T2`'s confession companion).

### IX. UNIFIED PLAYBACK DIAGNOSTICS

- **U1** — PlaybackDiagnostics is single observable. Every enumerated field is nullable or, where it is enum- or collection-valued, carries an explicit empty value (`eqStatus = ABSENT`, `daemonState = DORMANT`, `setCurWitnessHistory = emptyList()`). Static + Periodic + Event tiers. Top-level fields enumerated: `source`, `render`, `device`, `resamplerConfig`, `transportConfig`, `transport`, `pacing`, `coordinator`, `workflow`, `queue`, `outputPath`, `eq`, `eqStatus`, `configuredFidelityPolicy`, `daemonState`, `libraryResolution` (Static tier per `T1`; stored verbatim including null at session-build, never OR-ed), `setCurWitnessHistory` (Event tier `T3`, process-lifetime, NOT session-tier — the last 8 UAC1 SET_CUR witness records, appended from the session's terminal snapshot, PRESERVED by `resetSession()` so a dossier exported after an E06 carries the refused record; exported as `[SETCUR_WITNESS_HISTORY]`), and `clipCounts` (the `T2` confession companion, session-scoped, nullable before any session publishes, cleared by `resetSession()`; exported as `[CLIPPING]` under `X1` with the explicit null token when absent).
- **U2** — Trial report = serialization of PlaybackDiagnostics. Harness does not assemble from internals.
- **U3** — RunnerState derived from engine state (CoordinatorSnapshot + WorkflowSnapshot). Not separate state machine.

### X. CONSUMER CONTRACT

- **C1** — Consumers observe, never query. Only: subscribe, read, serialize, project.
- **C2** — UI projection only. No classification computation. No condition evaluation.
- **C3** — Debug consumer reads all fields. Missing needs = snapshot gap, not internal query.

### XI. EXCLUSIONS

Out of scope: library state, queue state, navigation state, user interaction state, presentation values. Application layers that do not yet exist.

**Amendment 2026-05-15 (engine-skip-event carve-out).** The "queue state" exclusion governs the **diagnostic snapshot surface** (PlaybackDiagnostics tiers / StateFlow snapshot fields describing queue position, ordering, navigation). It does NOT exclude **engine-emitted track-skip events** from the `coordinator.errors` / `ViewModel._errors` → error-card pipeline. Skip errors are first-class engine errors: when the engine fails to open a URI at probe time, it emits `addCoordinatorError(humanizedSkipMessage(...))` and dispatches `SessionTerminated(SKIPPED)` to auto-advance. The error card is the sole user surface; no separate skip-surface exists. This is engine-layer state (failure-to-open at the engine's URI seam), not queue-layer state (queue position / navigation), and is therefore in scope for the engine's error-card pipeline despite touching a track within the queue.

**Amendment addendum 2026-05-16 (file-mode single-signal variant).** This addendum extends the carve-out's coverage to file-mode user-tap failures (PE:3486 `onFileSelected`, PE:3511 `startFilePlayback`). File-mode has no queue FSM to unwind and no auto-advance peer; the file-mode variant emits ONLY `coordinator.addError(...)` with no `SessionTerminated` dispatch. The underlying §XI logic is unchanged — engine-layer failure-to-open is engine-layer state, lawful for the error-card pipeline — but the carve-out's mechanism degrades cleanly from dual-signal (queue-mode: addError + SessionTerminated) to single-signal (file-mode: addError only) per the doctrinal frame "the engine voices every user-tap failure on the start-track / session-create path." Both variants are in scope for the engine's error-card pipeline; neither is excluded by §XI's "queue state" / "navigation state" / "user interaction state" categories.

### XII. EVOLUTION LAW

- **E1** — New fields require named consumer and purpose.
- **E2** — Fields not removed without deprecation (one change minimum).
- **E3** — Charter governs all future changes touching diagnostic surface.

### XIV. EXPORT SURFACE DOCTRINE

The diagnostic snapshot is one layer; its serialization to text (or any future
format) is another. The data model law `P4` ("absent > fabricated") governs
what the producer holds. The export surface law below governs what the
serializer emits. They are layered, not redundant.

- **X1 — Silence Is Data.** (Foundational) Any text-or-structured serialization of the
  diagnostic snapshot must name every field of every bounded type the
  serializer admits, populated or not. Fields whose value is null or whose
  parent struct is null are emitted with an explicit null token (`(null)`),
  never elided. Whole-section omission of the form `?: appendLine("No X
  data")` is forbidden. The consumer of an export — a reader of a tester report, a future maintainer reasoning about a defect, an external auditor of the engine — must be able to distinguish
  "field is genuinely null" from "section was never emitted" from "serializer
  doesn't know about this field." Absence-from-output is corruption of the
  record; the explicit null token is its repair.

  **Scope.** Applies to every diagnostic-export surface that admits the
  bounded reachable graph rooted at `PlaybackDiagnostics`. Bounded set is declared per change. New
  diagnostic-export surfaces (JSON, structured logs, crash bundlers) inherit
  this law and must declare their own bounded set under the same doctrine.

  **Variant clarification.** For sealed-variant types (e.g.
  `RenderTruth.PcmRender` / `RenderTruth.DsdRender`), schema ownership and
  emission are distinct. The exporter emits every variant's fields under
  every variant branch — fields owned by the inactive variant render with
  the null token. Omission-by-variant reproduces the same silent-omission
  defect class this law forecloses.

  **Out of scope.** Crash logs, stack traces, raw URBs, and other surfaces
  that are not serializations of the diagnostic snapshot are not bound by
  this law. They have their own provenance and their own omission rules.- **The gain lines through a gliding crossfade.** Through a Wide crossfade between tracks of unequal normalization, the export's gain line reads native state and shows the factor on the wire: the louder level through a crossfade into a quieter track, then the next track's. The gain rows read `displayed` and show the playing track's level from the marker, which is the level it is heard at, except where the crossfade's law lowers it. Both are true; neither is a fabrication, and no field differs from today's.

### XV. ACCEPTANCE CRITERIA

- SourceMetadata populated for all decoder paths
- bitDepth null for lossy — never fabricated
- decoderPath is enum — not string
- RenderFidelity computed by engine — never by consumer
- resampleRatio is Double? — not formatted string
- DeviceDiagnostics carries vendorId, productId, scanLog
- Wound 4 closed — scanner log returned with result, not global
- Wound 9 closed — structured JNI long[] array, not string protocol
- Law Tr4 enforced — no consumer accesses JNI directly
- F2 closed — coordinator threading declared and enforced
- PlaybackDiagnostics StateFlow exposed by engine core
- Periodic snapshots assembled atomically (T5)
- Trial report from PlaybackDiagnostics serialization
- RunnerState derived from engine state
- No consumer queries engine internals
- All field names follow D1 (meaning not origin)
- All numeric fields follow D6 (units in names)
- No marketing quality labels
