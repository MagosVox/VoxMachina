# Vox Machina Charter

**Law tier:** Open to amendment, except clauses marked Foundational

## I. Foundational Philosophy

1. **Build for truth, not convenience (Foundational)** — No layer may pretend to know more than it knows. No state may be implied when it can be named. No "probably fine" behavior may cross a seam uninspected. Reject unsupported sources explicitly. Declare transformations explicitly. Fail at the seam that failed, not three layers later.

   > **Footnote (construction) (Foundational):** The "seam" of the third clause denotes the **inter-layer seams within the Engine's own architecture** — the boundaries of the §III layer taxonomy (Source Ingress → Admission → Transformation → Session → Sink/Transport → Coordinator → Workflow). The companion clause proves the referent: *"Fail at the seam that failed, not three layers later"* — "layers" are the Engine's architecture, and "seam" is the boundary between them. The Engine's witness **has always had a terminus**: the Sink/Transport layer. Even under `BIT_PERFECT` the Engine witnesses bytes only **to the transport handoff** — it does not inspect the DAC's internal conversion, the analog stage, or the acoustic output; were "no uninspected seam" absolute to the speaker cone, `BIT_PERFECT` itself would violate this clause. The **Heretical Path** inspects every internal seam exactly as the sacred path does (decode → transform → session → sink, all witnessed); what it changes is the **location of the terminal handoff** — the terminus moves *earlier*, from the USB-isochronous transport the Engine commands to the AudioFlinger handoff it does not — and it **confesses the relocation** (the Opacity row marks precisely where the terminus now sits). Under this construction the third clause is **not violated**: no internal seam is crossed uninspected; the route relocates and confesses a *terminal boundary* this clause never governed. This is an **explicit construction (not silent divergence)** and is **binding precedent**. The route's admission is conditional on `charter.H0`–`H4`; break any one and the admission is void, not degraded.

2. **Policy precedes runtime (Foundational)** — Before runtime begins, the build must know: what the source is, whether it is admissible directly, what transformations are required, what target stream shape shall result. Runtime is not where eligibility is negotiated.

   > **Footnote (Foundational):** "Policy" in the §I.2 sense refers to **session-build admission decisions**: Fidelity Policy (the four USB-engine values: WIDE/SOURCE_MATCHING/BIT_PERFECT/MODULATED_DSD), DSD Transport Override (Auto/ForceDoP/ForceDoPCeiling/ForcePcm), source admission policy, and DVC master enable (the contained-heresy structural toggle). These are settled before runtime begins and cannot change mid-session without a structural rebuild. **DSP configuration** (EQ master enable, Convolver master enable/IR, Resampler filter mode, DVC dB level, Channel Balance) is **not policy in the §I.2 sense** — it is dynamic state governed by the `diag.T1` dynamic sub-tier and changes via hot-swap or live-read without a rebuild. The distinction between policy (deferred, structural) and DSP configuration (live, dynamic) is the load-bearing axis of this footnote. See `diag.T1` (structural/dynamic sub-tiers) and `charter.D5` (Apply Now) for the mechanisms this distinction governs. *Rider:* the DSD Transport Override is honoured only under Source Matching; under Wide, Bit Perfect and the Modulated DSD creed it is inert (the effective override collapses to Auto and the stored value is never written), so its listing here as a session-build admission decision describes Source Matching alone.

   > **Footnote (the four USB-engine values) (Foundational):** The fourth USB-engine value, **MODULATED_DSD**, is settled at session build as the other three are, with the wayward pair (HERETICAL / PENITENT) forking at the service before the Engine is invoked. It is a posture admitted only against a witnessed native DSD alternate (a refusal is returned typed, and surfaced); its construction is recorded at `architecture.md` §Fidelity Policy — the Four USB-Engine Values.

   > **Footnote to Charter §I.2 (construction) (Foundational):** Where a file inscribes more than one presentation of its programme, each separately and losslessly coded (the stereo presentation of a TrueHD or MLP stream beside its multichannel one), "the source" of a stereo session is the stereo presentation the file inscribes. Selecting it is not a transformation: no sample is computed, and every sample of that presentation reaches the wire unchanged. The construction reaches inscribed presentations only. A stereo signal that the Engine or a decoder computes from other channels is a downmix, and is never the source.

3. **Transform first, session second (Foundational)** — The session consumes only a lawful PcmFloatSource already shaped for playback. Mono duplication, multichannel downmix, resampling happen before session creation.

4. **Session is narrow** — The session is not a coordinator, decoder, scanner, UI model, or policy engine. It is a paced runtime loop over a lawful source and a lawful sink.

5. **Coordinator sits above session** — Hardware lifecycle (attach/detach/permission/connection/descriptor rescan/session invalidation) are coordinator concerns.

6. **Android belongs at the edge** — Core logic is plain Kotlin. No Context, Uri, UsbManager, UsbDevice, or UsbDeviceConnection in core orchestration/policy layers unless no narrower boundary is possible.

7. **Diagnostics are part of the design (Foundational)** — The machine must be inspectable while broken. Distinct truth surfaces for: decode, admission policy, transforms, session/pacing, transport, coordinator, workflow.

8. **Seamlessness before efficiency (Foundational)** — A cost or dormancy cure may not buy its savings with a seam the listener can perceive: a control that appears late, a blink, a stutter, a flicker when a read is re-run. Where a saving would show a seam, the cure is reshaped (pre-warm, hold the previous state through the gap, cancel without a visible reset) or dropped. Dormancy is lawful when it is invisible: nothing runs while nothing is shown, and the surface arrives whole when the listener calls. Efficiency is pursued only within what the listener cannot perceive.

9. **The labor never reaches the listener (Foundational)** — "We labored hard, that the labor never reach you." The complexity of the Engine's work (classification, conflict detection, confidence tiers, re-derivation, per-format tag mechanics) is the Engine's burden, and is never pushed onto the listener as cognitive load or as a decision they must understand to get a good result. The default path is the effortless, safe one: a listener who does nothing clever still gets a correct, non-destructive outcome, and a destructive choice is available the instant they reach for it, never demanded. Power and precision are discoverable when wanted and invisible when not, never a wall of controls to reason through. Confirmations inform about consequence; they are not a gauntlet. Honesty to the listener is not the same as making the listener do the Engine's labor: the truth is surfaced cleanly and the mechanism carried silently.

10. **The listener is not an instrument (Foundational)** — The Engine never depends on a listener's answers, exports or experiments to find or fix a fault, and no support loop asks a listener for anything: no request for a diagnostics export, no questionnaire, no request for a single datum. A fault is witnessed by the Engine itself and reproduced on the bench. Where a fault cannot be reproduced on bench devices, the lawful outcomes are a bench experiment that tests the hypothesis class independently of the reporter; an Engine-side witness improvement so that the next occurrence reports itself unasked; or a recorded known issue with a reopen condition.

11. **The Engine does not court growth (Foundational)** — The Engine rejects non-engineering growth levers: courting DAC vendors and co-marketing with them (a "witnessed by" arrangement); presenting the device concordance as public per-DAC pages or as a funnel, since it is a descriptor register that keeps the Engine truthful and not a marketing asset; and publishing measurement or witness protocols as a campaign. Questions of how the Engine earns listeners are answered from the engine and the charter (field defects, DAC quirks), never from marketing, courtship or community-campaign levers.

## III. Core Architectural Layers

1. **Source Ingress** — Probe extractor truth, create decode pipeline, normalize to float PCM for all policies that engage the DSP domain. When the active policy and transport mode guarantee that no float-domain processing will occur, the source's native encoding may be preserved through to the transport layer. Expose source format honestly, propagate EOS and failure explicitly.
2. **Admission Policy** — Determine: admitted directly / requires transformation / rejected. Explicit, machine-actionable, reproducible.
3. **Transformation** — Channel-shape first, rate-shape second. Each transform preserves frame integrity, EOS truth, close semantics.
4. **Session** — Paced reading, packing, sink writes, local diagnostics. Consumes lawful source only.
5. **Sink/Transport** — Native sink open/close, frame alignment law, USB interface/alt config, packetization, transport diagnostics.
6. **Coordinator** — Hardware presence, permission state, connection validity, descriptor scan truth, active session ownership.
7. **Workflow** — One-file playback request orchestration, probe + admission + transform composition, coordinator-mediated start/stop.

## IV. Laws

### Source Ingress Laws
- A1: Source truth explicit (rate, channels, encoding, bit-depth, duration) (Foundational)
  - **A1.3 — Honor-or-fallthrough.** Metadata extractors yield null at a seam that has nothing to say; consumers degrade gracefully (null return cascades to the URI fallback or next witness in priority). This permits seamless fallthrough when a service is unavailable, when a format is not handled by the witness, or when structured parse fails but best-effort recovery is available. No extractor throws to violate this contract; extraction is best-effort. Extractors that synthesize a non-null degraded result in lieu of null (the I3a contract) are equally compliant — the prohibition is on throwing, not on the choice between null-return and degraded-synthesis. Distinguished from `library_charter.md §II.2 (Playback Resolver Fallthrough)` — the latter governs playback-time file-resolution substitution, while A1.3 governs extractor witness dispatch. Anchors the I3 / I3a / I3b contracts already in code.
  - *Note: A1.1 and A1.2 are reserved; A1.3 is a named extension of A1's truth-sourcing principle.*
- A2: EOS explicit on every terminal decode path
- A3: Buffered source distinguishes: empty-for-now / exhausted / closed / failed. Zero-frame read ≠ automatic EOS
- A4: Frame law: samples == frames × channelCount (Foundational)

### Policy Laws
- B1: Admission explicit (admitted / requires transformation / rejected) (Foundational)
- B2: Reasons named
- B3: Policy output carries enough truth to act
- B6: Monotonic latches for divergence detection. A divergence latch transitions only from FALSE → TRUE (one-way set). The sole clearing path is owned by exactly one mechanism (typically session rebuild); no other code may clear it. A latch MUST NOT carry false-positives that clear themselves — once raised, it holds until the canonical clearing event. B6 governs engine-internal behavioral invariants that carry policy weight, even where its mechanical site is §F (coordinator). HC1 is the first named instance. Test harnesses operating outside the production session lifecycle MAY reset the field for state isolation; B6 governs production clearing paths exclusively.
- B7: Contained heresy (Foundational). Under `BIT_PERFECT` the Engine refuses the processor chain (equalizer, convolver, crossfeed, auditory compensation); its one carve-out is the digital volume gain, enabled by the Digital Volume Control master enable. The master enable is settled when the session is built, and a change of it takes effect through a session rebuild; the level moves live. With it on, a gain stage joins the session after the reservoir, dithered at output depths under 32 bits, and the session's fidelity classification is never `BIT_PERFECT`: the stage classifies as lossless processing, and the classification takes its attenuated (`_ATT`) form. A DSD source takes no gain in its bitstream, so with the master enable on it is decimated to PCM before the gain stage. The channel-balance trims share this carve-out and have none of their own: they are gain factors of the same stage, are not applied while the master enable is off, and with it on add no tier beyond the one the master enable already declares. Normalization through the digital sink and audio-focus ducking ride the same gate: with the master enable off, digital-sink normalization resolves to unity and, under `BIT_PERFECT`, a duckable focus loss is ignored, leaving the signal untouched; with it on, the music ducks. `MODULATED_DSD` refuses software volume whatever the stored enable says; the stored enable is kept and applies again when that posture is left. Hardware volume control, a control message to the DAC that alters no byte of the stream, is outside this clause.
- B8: Withhold only on certainty (Foundational). The Engine does not withhold a capability a DAC advertises unless the withholding rests on absolute certainty; otherwise it respects what the DAC advertises. Certainty is arithmetic or physical: the endpoint cannot carry the packet, or the sink cannot emit the container. A guess is not certainty: an unread clock range, a suspicion that descriptors over-claim, a missing witness and a per-device allow-list are not grounds to withhold. Where certainty is absent the capability is credited and its provenance is recorded in diagnostics. When the Engine does withhold, it records the cause, and it never tells the listener that the DAC lacks what it advertises.

### Transformation Laws
- C1: Transforms are source-side only (never in session) (Foundational)
- **charter.C1(a) — The Passage (Wide and Heretical).** Under the session's own classified Wide policy, on the float payload domain and the RESERVOIR transport, ONE site inside the session is lawful: past the DSP chain, at the packer's input, the outgoing track's tail and the incoming stream are summed, out = cA(k)·wA·A + cB(k)·wB·B, wA = cos θ/(cos θ + sin θ), wB = sin θ/(cos θ + sin θ), θ from 0 to π/2 over the span; cA(k) = min(gA, g(k))/W and cB(k) = min(gB, g(k))/W, where g(k) = gFrom + (gB − gFrom)(k+1)/R is the heard level gliding across the R-frame span and W is the wire factor the crossfade plays under: W = U = max(gA, gB), with gFrom = gA, when the factor is held to the crossfade's edge (into a louder track, or into a quieter one when the sink holds it: B's native entry moved under DIGITAL with DVC on, or the DAC's level held through the crossfade under HARDWARE with a usable volume control), and W = gB, with g ≡ gB, otherwise. Both scales are ≤ 1, so the sum never exceeds the larger scaled input; gA = gB gives cA = cB = 1. Two callers: the natural Passage's held tail, and the skip fade's withdrawn frames. One further transform is lawful at this site, only ahead of a crossfade planned at engagement and validated once the incoming track has committed, the sum following unless a user action or a cancellation discards it: when a tempo is measured at the outgoing track's end and at the incoming track's start and the incoming one is within 10% of the outgoing, the outgoing track's held frames may be time-stretched, pitch preserved, so that the two measured beat periods match and the beats they carry fall together through the sum. The skip fade's withdrawn frames take it in the sum only. For them the match is planned at the cut, not at engagement, and the outgoing beat is the one measured for the part of the outgoing track at the cut, not at its end; the limit is unchanged. The incoming track is never stretched. No other transform at this site; no policy but WIDE reaches this site. Under HERETICAL, on the AudioTrack float chain, the same sum, and ahead of it the same one transform of the outgoing track's held frames, are lawful at one site: after the resampler and the effects, before the gain stage, over frames the session has read ahead of what it has written. The wire factor there is always held to the crossfade's edge. The same match and the same limit apply, and the incoming track is never stretched. A skip on this path takes the match as the skip fade does: planned at the cut, with the outgoing beat measured at the cut. PENITENT, native DSD and every other policy keep the refusal.
- C2: Each transform preserves lawful contracts (Foundational)
- C3: Channel-shape transforms (phase 0) precede rate-shape transforms (phase 1). This order is law, not convention — correct behavior MUST NOT depend on caller list ordering or enum ordinal. New transforms MUST declare their phase on introduction.
- C4: Transformed sources must be re-evaluable
- C5: DSD adapter-boundary interleave contract (Foundational). Adapters MUST deliver interleaved bytes as an honest transpose of the source layout — no synthesis, no padding stripping that loses truth, no reordering that obscures the source's native byte sequence.

### Session Laws
- D1: Session is narrow (reads, pacing, packing, writes, diagnostics only). **charter.D1 (widened).** Under a Passage only, the session also holds the outgoing tail at the packer's input, releases it unmixed when the fade is forfeited, and disposes it at its flush sites. Neither phase exits while a release is owed, and the pacing loop never ends while the tail is held. For the skip fade, the session also withdraws the outgoing track's unplayed ring bytes at the cut, and holds them as the segment until they are played on alone, mixed or disposed. For the skip fade the session also runs the bridge closures carried by the T14 request, as it runs the natural Passage's placement: B's seed inside the cut; the level callback once at the mix's first chunk, which places B's entry and returns the law; and, for a beat-matched skip, the publication of the stretch figures at that same chunk. The Heretical session holds the outgoing tail ahead of its gain stage under the same rule: released unmixed when the fade is forfeited, disposed at a stop or a seek, and otherwise never left unplayed by the pacing loop, save those frames past the mix at a skip. With a skip length set it holds a standing tail throughout, and plays it out before a track ends whose end will not be mixed.
- D2: Pacing law explicit (sleep only when ahead, count lateness when late)
- D3: Completion law explicit (requires lawful EOS, not mere absence of data)
- D4: Result truth must agree with emitted work (Foundational)
- D5: Apply Now is a reservoir-drain mechanic, not a state-synchronization mechanic. Live state is already in sync at the time the user taps Apply Now — every new sample entering the chain reflects the current `DynamicTruth`. The reservoir is a physical buffer (post-pipeline integer audio held for USB transport jitter immunity); samples already in it are post-processing and cannot be retroactively re-processed. Apply Now drains the reservoir so that live-state changes the user has already made become audible immediately rather than after the natural reservoir lifetime expires.

### Transport Laws
- E1: Frame alignment sacred: bytes.size == frameCount × bytesPerFrame (Foundational)
- E2: Transport is not policy
- E3: Open-time truth must be logged (alt, endpoint, bytesPerFrame, subslot, bit, packet length, sync type, clock programming success)
- E4: USB audio control programming (SET_CUR) must be explicit and logged — both UAC2 (clock-entity-addressed) and UAC1 (endpoint-addressed, USB Audio 1.0 §5.2.3.2.3.1)

### Coordinator Laws
- F1: Coordinator owns lifecycle truth (single source of truth)
- F2: Dead sessions are not resurrected
- F3: Coordinator is event-driven

### Workflow Laws
- G1: One-file workflow explicit (source, probe, admission, transform, runtime, outcome)
- G2: Workflow outcomes distinct: completed / stopped / failed / rejected
- G3: Workflow does not bypass coordinator

## V. Required Truth Surfaces

1. **Decode**: extractor mime/rate/channels, codec output encoding, first frame time, frames produced, EOS signaled, error
2. **Transform**: transforms applied, input/output rate/channels, clipping, resample stats
3. **Session**: frames emitted, target frames, empty-read count, elapsed, drift, peak drift, late chunks, terminal reason
4. **Transport**: alt, endpoint, feedback endpoint, bytes per frame, packet length, total bytes/frames written, write count, last native error
5. **Coordinator**: hardware/permission/connection/profiles/session state, last lifecycle error
6. **Workflow**: selected source, probe truth, admission result, transform summary, coordinator summary, terminal result

## VI. Anti-Patterns Forbidden (Foundational)

1. Silent fallback logic
2. Android leakage into core layers
3. Session bloat
4. Result lying (no "Completed" with no actual work unless source explicitly empty)
5. Diagnostic ambiguity
6. Transport guesswork (no inferred altsetting truth)
7. Constructor bypass heresy in tests

## VII. Testing Doctrine

- Core logic plain-JVM testable
- Edge adapters thin
- Contract tests mandatory (frame law, EOS law, close law, transform order, result classification)
- Control paths (generated tone/silence) remain available

## IX. Platform Edge Laws

PE entries below adopt the `### / #### Principle / #### Known layer expressions` multi-layer format.

### charter.PE1 — AudioFlinger Output Confinement (Foundational)

#### Principle (normative)

AudioFlinger output touchpoints are confined to the Bound Malediction Daemon AND to the heretical pipeline's sanctioned sinks. No component of the engine, render pipeline, queue layer, DSP layer, or session layer may instantiate `android.media.AudioTrack` or write samples to AudioFlinger outside these declared sites. The daemonhost (`service/scheduler/`) remains the sole sealed threshold for engine-side AudioFlinger surface; the heretical pipeline's `HereticalAudioTrackSink`, `HereticalDsdAudioTrackSink` and `HereticalAAudioSink` (`heretical/session/`) are the sanctioned threshold for listener-elected heretical-family playback. The narrowing-by-enumeration discipline holds: any future addition requires an explicit doctrinal amendment, not silent expansion. Imports of `AudioAttributes` / `AudioFormat` / `AudioFocusRequest` that construct no output are enumerated in the allowlist in `Doctrine/audioflinger_surface_allowlist.md` and are extended only as its Growth Prohibition allows.

#### Known layer expressions (informational)

- **Daemon layer — field-witnessed** (CANONICAL): `BoundMaledictionDaemon` is the sole engine-side `AudioTrack`-allocating component in `app/src/main`. Lint enforcement: `AudioFlingerOutputConfinementDetector` flags any `android.media.AudioTrack` instantiation outside the two permitted packages. The rule lives in the `:lint-checks` module and is ship-blocking.
- **Heretical layer — sanctioned by enumeration** (CANONICAL): `HereticalAudioTrackSink` (`heretical/session/`) instantiates `AudioTrack` for listener-elected Resigned (HERETICAL policy) playback. `HereticalAAudioSink` (`heretical/session/`) wraps the native AAudio rate-honored path — EXCLUSIVE or SHARED tier — for Penitent (PENITENT policy) playback — it does not instantiate `android.media.AudioTrack` but is the sanctioned AAudio output site in the same package. `HereticalDsdAudioTrackSink` (`heretical/session/`) instantiates `AudioTrack` for listener-elected Resigned (HERETICAL policy) DSD playback. All three are enumerated in `Doctrine/audioflinger_surface_allowlist.md`.

*Descends from `charter.§I.6` ("Android belongs at the edge"). Namespace: PE (Platform Edge).*

### charter.PE2 — Engine-Owned Device Exclusivity (Foundational)

#### Principle (normative)

When the engine has claimed a USB device via usbfs
(`UsbDeviceConnection.claimInterface` with `force=true`), no in-process framework
`AudioTrack` may route to that device through AudioFlinger. Framework
`AudioTrack`-allocating components in Vox SHALL apply equivalent route discipline
via `setPreferredDevice(TYPE_BUILTIN_SPEAKER)` with `TYPE_BUILTIN_SPEAKER_SAFE`
fallback, mirroring the pattern in `BoundMaledictionDaemon.attemptBind`. This extends to transitive allocators such as `MediaPlayer`, whose internal `AudioOutput::open` constructs an `AudioTrack`. The wayward pair's sinks keep this discipline by `charter.H0`: the user's chosen output device when one is set, the built-in speaker as the floor.

The pin SHALL be applied **unconditionally** at every framework-`AudioTrack`-allocator
site, NOT gated on a runtime predicate such as `engineOwnsUsbDevice`. Conditional
gating is doctrinally disallowed because the engine may claim a USB device after
the gate evaluates and before `prepareAsync` allocates the framework AudioTrack —
a race window the unconditional pin closes by construction. Applying the discipline
when no engine USB session is active is lawful and harmless; the cost is one
sub-millisecond Binder round-trip per ambient activation.

#### Known layer expressions (informational)

The principle above is the law. The list below records the layer expressions known
to the doctrine, graded by field-witness maturity. The grading
is documentary, not normative: a layer is bound by the principle whether it appears
in this list or not.
- **Service layer — field-witnessed** (CANONICAL): `BoundMaledictionDaemon`'s
  route pin (`BoundMaledictionDaemon.attemptBind`, its `setPreferredDevice` call). Direct process-death evidence: every
  observed `restoreTrack_l` event on the daemon's `AudioTrack` routed to
  `AUDIO_DEVICE_OUT_SPEAKER` (output 13) via `selectedDeviceId 3` through Samsung
  One UI 8 / Android 16 BP2A.250605.031.A3.
- **Ambient/UI layer — extended by AudioRouting contract**
  (CANDIDATE → CANONICAL on verification): `AmbientStyleSingularity` and
  `AmbientStyleGlassVigil` apply the same pin to their `MediaPlayer` instances.
  `AmbientStyleVesperSmoke` plays through `AmbientStyleGlassVigil`'s holder and so carries
  the same pin; it adds no `MediaPlayer` construction site. The Noospherica, Aetheric
  Motes and Lightfall ambients are drawn by the same composable, each with its own film, and so carry the
  same pin; they add no `MediaPlayer` construction site either. The mechanism is AOSP-traced through
  `MediaPlayer.setPreferredDevice → mediaserver IPC → AudioOutput::mSelectedDeviceId
  → AudioTrack created with pin baked in`; field witness exists at sibling class
  but not at MediaPlayer class directly. Process-death logcat
  verification of `selectedDeviceId` propagation through `getOutputForAttrInt
  USAGE_MEDIA` is the canonization gate.
- **Kernel layer — EXPLORED AND SHELVED**: engine-exclusive snd-usb-audio
  eviction was disproved (`num_interfaces ≥ 1`
  keeps the ALSA card alive; AOSP `UsbAlsaManager.alsaFileRemoved` does not notify
  AudioPolicyManager). The principle is not invalidated; the implementation path
  proved unworkable.

Any future framework `AudioTrack` source in the Vox process SHALL apply equivalent
route discipline. Future framework-source additions to `app/src/main` (especially
under `ui/components/`) MUST be reviewed against PE2; absence of route discipline
is a quality issue at review.

**Migration trigger (per-component → centralized):** the per-component pin pattern
holds at N≤3 known framework-`AudioTrack` allocators (daemon + Singularity +
GlassVigil). When a fourth allocator appears in `app/src/main`,
the per-component pattern SHALL be reviewed for migration to a centralized
`VoxMediaPlayer.create()`-style factory (or equivalent lifecycle observer) that
applies the pin at construction time. The per-component pattern's value is its
verbatim mirror of the daemon's surface shape; that value erodes once the cohort
exceeds the comfortable scan radius of a single review pass.
The cohort this trigger counts is the allocators that carry the per-component speaker
pin: the daemon, Singularity and Glass Vigil. The Vesper Smoke, Noospherica, Aetheric Motes and
Lightfall ambients play through the Glass Vigil allocator, so the count stays at three. The two `AudioTrack` builders of the
heretical sinks are not in this cohort: they route to the session's chosen output device
at the session factory.

Lint enforcement (forward watch): a detector flagging `MediaPlayer` instantiation
in `app/src/main` without an immediately-adjacent `setPreferredDevice` call is
out-of-scope for PE2 but is named as future hardening.

### charter.PE3 — After the hand-over, the platform mixer is Android's (Foundational). On the heretical path (the HERETICAL and PENITENT policies, which play through the Android mixer) the Engine's duty ends at choosing the output, handing the audio over, and making sure it sounds on the device it chose. What Android does after that is not the Engine's concern: focus arbitration, routing internals, platform callbacks and their timing, and ducking, except that a call pauses the music on this path as on every other (`arch.PC.1`). The only defect on this path is audio that sounds somewhere other than where the Engine chose, or that does not sound when the Engine asked it to. This clause does not relax the USB path, where fidelity truth governs every seam.

### charter.PE4 — Level on the wayward paths is Android's (Foundational). On every heretical and penitent tier the Engine delegates output level entirely to Android: Android's own volume control governs, and the heretical path carries no digital-volume stage of its own. There is no unity-volume gap to warn about on the internal-output path. The Engine's digital-volume machinery and its affordances concern only a USB DAC that exposes no Feature Unit; they imply no missing volume control on any other route.

### charter.PE5 — AAudio sharing-mode values (CANON). The Engine's AAudio sharing-mode constants carry the platform's own values: EXCLUSIVE is 0 and SHARED is 1, in Kotlin and in native host stubs alike. No inverted constant and no compensating mapping stands anywhere, and any label or posture derived from a sharing mode reads these values.

### charter.H0-H4 — Conditions of the Heretical Path's Admission

The Heretical Path — the wayward pair, `HERETICAL` and `PENITENT` — is admitted only on these five conditions. Both postures are admitted under them: the conditions are the same for each, only the transport terminus differs, and the sinks each uses are enumerated in `charter.PE1`. Break any one condition and the admission is void, not degraded; the limb is then excised under H4.

- **H0 — Exclusivity (Foundational).** The wayward pair pins the user's chosen output device when one is set; with no route chosen it pins the built-in speaker (`TYPE_BUILTIN_SPEAKER`) as the floor. It is never unpinned and never opened with `setDeviceId(0)` or the platform default. Penitent pins its resolved preferred device, and the speaker floor applies on the AudioTrack fallback. It does so while holding `charter.PE2`'s engine-owned exclusivity.
- **H1 — Hermeticity (Foundational).** The heretical lane (`heretical/`) imports nothing from `engine.*` or `audio.*`. Where it needs engine behavior it holds its own copy, whose `// MIRROR:` header names the engine counterpart, and the copies that are not the same code are listed, with the reason, in `Doctrine/heretical_mirror_register.md`. The engine (`engine.*`) imports nothing from `heretical.*`.
- **H2 — Confession (Foundational).** No heretical surface asserts a fidelity the Engine cannot witness: the wayward pair's surfaces may claim only what the Engine can witness, and so claim no fidelity for a track the Engine does not witness, such as a network track opened by the platform decoder. No Sealed-Witness integrity is shown under `HERETICAL`, and the Opacity disclosure is present on every heretical diagnostic surface. A misleading user-facing label is itself a violation of H2. Penitent's Settings explainer carries the not-exposed inventory verbatim: volume curve site, HAL-side OEM effects, AudioFlinger-bypass-as-platform-contract, and ring latency contribution.

  *Construction.* Channel conform, mono fan-out and multichannel downmix alike, is source preparation upstream of the Penitent petition, outside the heretical badge vocabulary: the `Transformation` type carries rate, depth and DSP and has never modeled channel shape. This narrows H2's duty to carry every transformation for that badge vocabulary only. It does not reclassify multichannel downmix under the architectural Transformation layer (`charter.§I.3`, `charter.§III.3`), where the sacred path still classifies the same arithmetic `DSP_ACTIVE`. For channel conform, the Pipeline Card's CHANNEL CONFORM row is H2's confession, in place of the badge sub-line otherwise required for resample, repack and DSP: it names the operation and the order caveat, and renders whenever conform runs and never otherwise. The Penitent badge is the same with or without conform; the confession lives on the card.
- **H3 — Set apart (Foundational).** The route is presented behind the divider, badged distinct from bit-perfect. Its label, "Heretical" or an approved equivalent, must (i) not imply fidelity the Engine cannot witness; (ii) not position the route as a merely degraded variant of the Engine's own postures; (iii) not obscure that the Engine's witness closes at the relocated terminus. A label failing any of these fails H2.
- **H4 — Excisable (Foundational).** The heretical limb stays removable without scar to the Engine's own path: excising it restores the doctrine, and the Engine's unconditional witness floor. The `charter.PE1` positive-allowlist guard at `PlaybackEngine.setFidelityPolicy` is retained when the heretical limb is excised.

## X. Closing Charge (Foundational)

Let the source speak truth. Let policy judge it. Let transforms purify it. Let the session pace it. Let the coordinator command it. Let the transport obey it. Let diagnostics reveal it. Then, and only then, let the DAC sing.

## XI. Amendment — The Scope of the Sanctum

**Self-hosted media servers are within the Engine's sanctum (Foundational).** The listener's
own files, on the listener's own server — reached over UPnP/DLNA, the
Subsonic API family (Navidrome, Airsonic, gonic, Ampache, Funkwhale, LMS),
Jellyfin, or Plex — are the same library the Engine has always served, through
a different door. Native-API access to such servers is lawful Engine scope,
under two conditions that are conditions of admission, not aspirations:

1. **The byte-honest path or no path (Foundational).** Every native lane MUST use the
   server's untranscoded fetch (Subsonic `download`/`stream?format=raw`;
   Jellyfin `/Audio/{id}/stream?static=true`; Plex `/library/parts/{id}/file`)
   and MUST witness the received bytes (container magic + decode-identity)
   before any fidelity claim. A server that will not yield original bytes is
   refused with a typed, truthful reason — never silently accepted degraded.
2. **The wall stands where it always aimed (Foundational).** The Engine is not, and shall not
   become, a client of commercial streaming services. The prior prohibition's
   target was rented catalogs on other people's clouds; that prohibition is
   unchanged. Self-hosted was never its quarry.

**Authentication posture (Foundational):** authenticating
to one's own server is the user's own affair — "auth where auth is necessary."
The Engine stores per-server credentials in Keystore-backed encrypted storage,
transmits them only to the enrolled server they belong to, and never places
them in logs, diagnostics, or error surfaces. Credentials are entered by the
user alone.

**Egress posture (supersedes the WL-10 LAN-only wall for ENROLLED servers
only) (Foundational):** outbound network access is admitted to (a) the private address space
(RFC 1918 + loopback — the standing wall, unchanged for all discovery-derived
DLNA traffic), and (b) hosts the user has EXPLICITLY ENROLLED (entered URL or
account-linked resource), wherever they resolve — their server, their choice.
For the Plex lane only, plex.tv, `clients.plex.tv` and `*.plex.direct` are admissible as part of
enrollment. Multicast, link-local, and any-local destinations remain refused
always **as content hosts** — no stream, browse, art, or API connection is
ever made to such an address. That refusal does not bar the bounded LAN
*discovery-rendezvous* datagrams: SSDP multicast and the per-tongue
probes (Plex GDM multicast probe;
Jellyfin UDP-7359 broadcast probe) — one-shot, window-bounded, socket-level
send/receive under Path VI discipline, whose replies are prefill hints only;
no discovered datum is trusted, and no content connection admitted, until the
admission walls above are satisfied via a confirmed direct round-trip.
The connected-address verification
discipline (the DNS-rebind cure)
is preserved in full: enrollment admits a server, never a bare hostname
allowlist. Discovery-derived traffic gains nothing from this amendment.

**Trust posture (Foundational):** a server's TLS trust state — its TOFU certificate pin, its
trust-changed flag, its trust-ladder registration — **is scoped to the enrolled
server(s) that own it, and to no others.** (1) No unrelated unenroll strips a
co-owner's surviving pin: an unregister of a shared `(host,port)` trust slot is
ownership-gated. (2) No orphaned pin or trust-change row outlives its enrollment
— neither a process death in the confirm→persist window nor an unenroll may
leave a trust artifact behind its server. (3) A lane's trust-ladder registration
is **symmetric across enroll, rehydrate, and unenroll** — present on all three
paths or none — and **which lanes the ladder governs follows the certificate
trust model**: a self-signed / TOFU-pinned lane is governed; a CA-anchored lane
(Plex `*.plex.direct`, verified against a public root) is not. Trust, like the
credentials of the Authentication posture, is the enrolled server's alone; it is
never shared, never orphaned, and never asymmetric across the enrollment
lifecycle.

**Reaffirmation rider (Foundational):**

> *Charter Amendment XI is hereby reaffirmed and extended, not amended. XI.1's rule — that
> every native lane must use the server's byte-honest fetch and witness the received bytes
> before any fidelity claim, refusing typed and truthful when a server will not yield
> original bytes — is generalized across the full `FidelityPolicy` axis: a witnessed server
> transform is refused absolutely under `BIT_PERFECT`, `SOURCE_MATCHING`, and `WIDE` alike,
> [the policy axis is read by the Policy-axis rider below]
> with no admission branch reading policy at any of the Engine's seven network playback
> doors. `FidelityPolicy` continues to govern only the Engine's own
> downstream handling of a clean, admitted native source (`DsdRegimeRouter` and beyond) —
> it never governs whether a server-side transform is accepted; that question has exactly
> one answer, always. Transform authority belongs to the Engine's pipeline and the
> listener's policy alone; the server's only lawful role is to hand over the original file,
> unmodified, and the Engine witnesses the delivered evidence against every claim the
> server makes — never accepting an advertisement unexamined — before any fidelity claim
> is made.*
>
> *(The mechanism witnesses the evidence the
> stream yields (confession, headers, decoded truth) against the server's claims; a server
> whose claims and delivery are consistently wrong together lies beyond any witness that
> does not possess the original file. The Engine claims the witness it performs, no more.)*
>
> *(Cross-reference: the numeric
> leg of this delivered-evidence witness is corroboration-gated — a lone single-dimension
> catalog/delivery contradiction admits and is inscribed rather than refusing; refusal
> requires both dimensions confidently contradicting.
> "Refused absolutely" above governs a WITNESSED transform per the ratified
> witness definition, never a bare single-field inequality.)*

**Policy-axis rider (Foundational):**

> *"The full `FidelityPolicy` axis" in the Reaffirmation rider above is read as the four USB-engine
> values, which the axis carries (§I.2 footnote): `WIDE`, `SOURCE_MATCHING`, `BIT_PERFECT` and
> `MODULATED_DSD`. This reading is narrower than the phrase's literal reach, which would take in
> every value of the enum. A witnessed server transform is refused absolutely under each of the four
> alike, and no admission branch reads policy at any of the Engine's network playback doors.*
>
> *(Open to amendment.) The wayward pair, `HERETICAL`
> and `PENITENT`, forks at the service (`applyFidelityPolicy`, by `isHeretical()`) before any of
> the Engine's seven network playback doors, and so is not among them: on it a network track is
> opened by the platform decoder, outside the network witness, egress admission and the SSRF
> guard. This is accepted under `charter.H2`. The `network/util/FidelityWitness.kt` KDoc follows this rider.*
