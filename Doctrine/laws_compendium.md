---
name: Laws Compendium — Compiled Charter & Sub-Charter Index (Codified as Amended)
description: Index of every named law across the charter and its sub-charters, a namespace map of every public law file of Doctrine/, and the sole-home laws carried in full. Authoritative source for law citations in citing documents.
type: project
---
# Laws Compendium — Vox Machina Secundus

**Law tier:** Open to amendment, except clauses marked Foundational

### Codified as Amended — 2026-12-11

> **Purpose:** Compiled index of every named law across the charter and its sub-charters, with a namespace map of every public law file of `Doctrine/`: each law is named with its home file, and the sole-home laws are carried in full below. Documents citing laws reference this compendium and verify against the source file. Source files remain authoritative on conflict.
>
> **Citation convention:** Namespace collisions exist across files (`B`, `C`, `D`, `E`, `F`, `G`, `L`, `P`, `T`, `U`; see §8). Always prefix: `charter.D1`, `diag.D1`, `queue.D1`. Within a single unambiguous document, the prefix may be dropped. A file whose laws carry no dotted prefix is cited by file and label: `TRANSITION_CHARTER` T1, `bounded_egress_paths` Path III.

---

## §1. Citation Conventions and Namespace Map

Rows are sorted case-insensitively by prefix. Where the same prefix is reused across files, the primary owner appears first and reused rows follow.

**Section-numbering convention:** Sections inserted between existing whole-number sections use suffix letters (`§5a`, `§5b`, etc.) to preserve cross-references; future insertions continue the alphabet. (Current instances: `§5a` Engine Thread Contract, `§5b` JNI FD Ownership, `§5c` ids defined in the other public law files.)

| Prefix | Used in | Domain |
|---|---|---|
| `A` | charter | Source Ingress (A1–A4; A1.3 sub-clause of A1; A1.1 and A1.2 reserved) |
| `arch.DM` (external) | architecture | Authored Downmix stage (`arch.DM1`–`arch.DM5`); defined in `architecture.md`; not compendium-mirrored |
| `arch.DSP` (external) | architecture | DSP Chain Configuration Contract (`arch.DSP.1`–`arch.DSP.6`); defined in `architecture.md` §DSP chain; not compendium-mirrored |
| `arch.PC` (external) | architecture | Phone-call pause (`arch.PC.1`); defined in `architecture.md`; not compendium-mirrored |
| `arch.SCH` (external) | architecture | Schema versions (`arch.SCH.1`); defined in `architecture.md`; not compendium-mirrored |
| `B` | charter | Policy (B1–B3, B6–B8 — B4/B5 reserved) |
| `B` (reused) | BUFFER_INGRESS_CHARTER | Buffer & Ingress (B1–B12), defined in `BUFFER_INGRESS_CHARTER.md`; its former labels are listed in its ID index |
| `C` | charter | Transformation (C1–C5) |
| `C` (reused) | diag | Consumer Contract (C1–C3) |
| `C` (reused) | queue | Crossfade Foundation (C1–C3, grouped) |
| `Convention #` | now_playing_conventions | Now Playing AGSL conventions (#1–#12; #5, #6 and #10 reserved, #7 retired) |
| `CP` | queue | Cut-request laws (CP1–CP4) |
| `D` | charter | Session (D1–D5) |
| `D` (reused) | diag | Data Model Doctrine (D1–D6) |
| `D` (reused) | queue | Diagnostics (D1–D3) |
| `Dev` | diag | Device Diagnostics (Dev1–Dev3) |
| `E` | charter | Transport (E1–E4) |
| `E` (reused) | diag | Evolution Law (E1–E3) |
| `F` | charter | Coordinator (F1–F3) |
| `F` (reused) | diag | Fidelity Classification (F1–F5) |
| `G` | charter | Workflow (G1–G3) |
| `G` (reused) | queue | Generation (G1–G3) |
| `geometric` (external) | geometric_canon | Geometric canon clauses: constraints II.1–II.6 and Amendments I–VIII (`geometric.II.1`, `geometric.VI.1`, `geometric.VIII.1`); legacy and retired labels in its ID index; defined in `geometric_canon.md`; not compendium-mirrored |
| `H` | charter | Conditions of the Heretical Path's Admission (H0–H4) |
| `jni` | jni_fd_ownership | FD Ownership Contract (`jni.fd1`–`jni.fd5`; fd5 = cross-process Binder PFD + synchronous-transport corollary) |
| `L` | queue | Queue Architectural (L1–L3) |
| `library` | library | Library Layer Sub-Charter (`library.L1`–`library.L3`) |
| `P` | diag | Purpose (P1–P4) |
| `P` (reused) | queue | Prewarm (P1, P2, P4, P5) |
| `Path` | bounded_egress_paths | Permitted application-layer network egress paths (Path I–VI) and the Bounding Contract (§II), cited as `bounded_egress_paths` Path <n> |
| `PE` | charter | Platform Edge (PE1–PE5) |
| `PS` | queue | Pending Slot and Position Duality (PS1–PS7), defined in `queue_charter.md` |
| `Q` | queue | Queue Data Model (Q1–Q9, grouped; Q10) |
| `R` | queue | Transition Regime (R1–R3) |
| `registry` (external) | ui_canonical_registry | Registry clauses by section letter (H, A, E, V, B, N, T, C, D, P, S, M, O, L, K), e.g. `registry.L9`, `registry.L10`, `registry.L11`, `registry.V6`; retired IDs in its ID index; defined in `ui_canonical_registry.md`; not compendium-mirrored |
| `S` | queue | Skip (S1–S3) |
| `sanctum` | laws_compendium | Sanctum / Codex reveal-gate carriage (`sanctum.SF1`–`SF3`) |
| `SR` | diag | Source / Render Metadata (SR1–SR7) |
| `T` | diag | Snapshot Taxonomy / Tiers (T1–T5) |
| `T` (reused) | queue | Named Transitions — "Transition" not "Tier" (T11–T15) |
| `T` (reused) | TRANSITION_CHARTER | Transitions, prewarm and drain-swap (T1–T11), cited as `TRANSITION_CHARTER` T<n> |
| `attestation` | test_attestation_charter | The three attestations (`attestation.TA1`–`TA3`) |
| `tc` | threading | Engine Thread Contract (tc.Th1, Th2, Th4, Th5; Th3 a reserved gap) |
| `Th` | diag | Threading Contract (Th1–Th5) |
| `TP` | queue | Transition Policy (TP1, TP2, TP4) |
| `TR` | queue | Drain-Swap / Fifth Amendment (TR6, TR6(a)–TR6(e)); T14 Generation Trackers (TR7–TR9) |
| `TR` (reused) | TRANSITION_CHARTER | Law TR1 and Law TR3, the heading labels of its T4 and T3 |
| `Tr` | diag | Transport Diagnostics (Tr1–Tr4) |
| `U` | diag | Unified Playback Diagnostics (U1–U3) |
| `ui` | laws_compendium (§ui) | UI Render Pipeline — Compose Canvas + graphicsLayer / RenderEffect (U1–U2) |
| `WL` | laws_compendium | Named invariants (`WL-SB1`; `WL-FC1`, with `WL-FC1b` and `WL-FC1b-FIX1`; `WL-FC2`; `WL-HVC-P1`, `WL-HVC-P2`; `WL-SL-1`–`WL-SL-3`) |
| `X` | diag | Export Surface Doctrine (X1) |

Two public law files carry no clause IDs: `audioflinger_surface_allowlist.md` (cited by section: Verified Allowlist, Growth Prohibition, Daemon Confinement, Heretical Pipeline — Sanctioned Sinks) and `heretical_mirror_register.md` (its divergent-pairs rows are keyed by the heretical file).

### Foundational Philosophy (charter §I)

The eleven points of `charter.md` Section I are **doctrine, not formally numbered laws**. Cited as `charter.§I.<n>`.

### Type-name shorthand convention

Documents use `DynamicTruth` as a conceptual shorthand. In engine code the corresponding Kotlin type is `DynamicTruthSnapshot` (defined in `StructuralTruth.kt`). Similarly `StructuralTruth` maps to the same-named Kotlin type, and `ClassificationInputSnapshot` is consistent across documents and code. A developer grepping for `DynamicTruth` as a type will find zero matches — search for `DynamicTruthSnapshot` instead.

---

## §2. charter.md — Foundational Charter

Home: `charter.md`. Each row names the law and its home file; the home file carries the operative text and governs on any difference.

### §I. Foundational Philosophy

Cited as `charter.§I.<n>`.

| ID | Law | Home |
|---|---|---|
| `charter.§I.1` | Build for truth, not convenience | `charter.md` |
| `charter.§I.2` | Policy precedes runtime | `charter.md` |
| `charter.§I.3` | Transform first, session second | `charter.md` |
| `charter.§I.4` | Session is narrow | `charter.md` |
| `charter.§I.5` | Coordinator sits above session | `charter.md` |
| `charter.§I.6` | Android belongs at the edge | `charter.md` |
| `charter.§I.7` | Diagnostics are part of the design | `charter.md` |
| `charter.§I.8` | Seamlessness before efficiency | `charter.md` |
| `charter.§I.9` | The labor never reaches the listener | `charter.md` |
| `charter.§I.10` | The listener is not an instrument | `charter.md` |
| `charter.§I.11` | The Engine does not court growth | `charter.md` |

### §IV. Core Architectural Laws

| ID | Law | Home |
|---|---|---|
| `charter.A1` | Source truth explicit | `charter.md` |
| `charter.A1.3` | Honor-or-fallthrough (null metadata cascades) | `charter.md` |
| `charter.A2` | EOS explicit on every terminal decode path | `charter.md` |
| `charter.A3` | Buffered source distinguishes empty/exhausted/closed/failed | `charter.md` |
| `charter.A4` | Frame law: samples == frames x channelCount | `charter.md` |
| `charter.B1` | Admission explicit (admitted/transform/rejected) | `charter.md` |
| `charter.B2` | Reasons named | `charter.md` |
| `charter.B3` | Policy output carries enough truth to act | `charter.md` |
| `charter.B6` | Monotonic latches for divergence detection | `charter.md` |
| `charter.B7` | Contained heresy | `charter.md` |
| `charter.B8` | Withhold only on certainty | `charter.md` |
| `charter.C1` | Transforms are source-side only | `charter.md` |
| `charter.C1(a)` | The Passage (Wide and Heretical fade inside session; the outgoing tail may be tempo-stretched) | `charter.md` |
| `charter.C2` | Each transform preserves lawful contracts | `charter.md` |
| `charter.C3` | Channel-shape transforms precede rate-shape transforms | `charter.md` |
| `charter.C4` | Transformed sources must be re-evaluable | `charter.md` |
| `charter.C5` | DSD adapter interleave is an honest transpose | `charter.md` |
| `charter.D1` | Session is narrow (incl. Passage widening) | `charter.md` |
| `charter.D2` | Pacing law explicit | `charter.md` |
| `charter.D3` | Completion law explicit | `charter.md` |
| `charter.D4` | Result truth must agree with emitted work | `charter.md` |
| `charter.D5` | Apply Now is a reservoir-drain mechanic | `charter.md` |
| `charter.E1` | Frame alignment sacred (bytes == frames x bytesPerFrame) | `charter.md` |
| `charter.E2` | Transport is not policy | `charter.md` |
| `charter.E3` | Open-time truth must be logged | `charter.md` |
| `charter.E4` | USB audio control programming explicit and logged | `charter.md` |
| `charter.F1` | Coordinator owns lifecycle truth | `charter.md` |
| `charter.F2` | Dead sessions are not resurrected | `charter.md` |
| `charter.F3` | Coordinator is event-driven | `charter.md` |
| `charter.G1` | One-file workflow explicit | `charter.md` |
| `charter.G2` | Workflow outcomes distinct | `charter.md` |
| `charter.G3` | Workflow does not bypass coordinator | `charter.md` |
| `charter.PE1` | AudioFlinger Output Confinement | `charter.md` |
| `charter.PE2` | Engine-Owned Device Exclusivity | `charter.md` |
| `charter.PE3` | After the hand-over, the platform mixer is Android's | `charter.md` |
| `charter.PE4` | Level on the wayward paths is Android's | `charter.md` |
| `charter.PE5` | AAudio sharing-mode values | `charter.md` |
| `charter.H0` | Exclusivity | `charter.md` |
| `charter.H1` | Hermeticity | `charter.md` |
| `charter.H2` | Confession | `charter.md` |
| `charter.H3` | Set apart | `charter.md` |
| `charter.H4` | Excisable | `charter.md` |

---

## §3. diagnostic_surface_charter.md — Diagnostic Surface Sub-Charter

Home: `diagnostic_surface_charter.md`. Each row names the law and its home file; the home file carries the operative text and governs on any difference.

### §I. Purpose (P1–P4)

| ID | Law | Home |
|---|---|---|
| `diag.P1` | Single purpose: observable state | `diagnostic_surface_charter.md` |
| `diag.P2` | Two consumers, one surface | `diagnostic_surface_charter.md` |
| `diag.P3` | Engine publishes, consumers observe | `diagnostic_surface_charter.md` |
| `diag.P4` | No fabrication; unknown = null | `diagnostic_surface_charter.md` |

### §II. Snapshot Taxonomy (T1–T5)

| ID | Law | Home |
|---|---|---|
| `diag.T1` | Static tier (structural + dynamic sub-tiers) | `diagnostic_surface_charter.md` |
| `diag.T1(a)` | Structural sub-tier | `diagnostic_surface_charter.md` |
| `diag.T1(b)` | Dynamic sub-tier | `diagnostic_surface_charter.md` |
| `diag.T2` | Periodic tier (100 ms) | `diagnostic_surface_charter.md` |
| `diag.T3` | Event-driven tier | `diagnostic_surface_charter.md` |
| `diag.T4` | Tiers do not collapse | `diagnostic_surface_charter.md` |
| `diag.T5` | Snapshot atomicity | `diagnostic_surface_charter.md` |
| `diag.T5(a)` | Periodic tier atomicity | `diagnostic_surface_charter.md` |
| `diag.T5(b)` | Static tier classification input | `diagnostic_surface_charter.md` |

### §III. Data Model Doctrine (D1–D6)

| ID | Law | Home |
|---|---|---|
| `diag.D1` | Fields named for meaning | `diagnostic_surface_charter.md` |
| `diag.D2` | Nullable for absent/meaningless | `diagnostic_surface_charter.md` |
| `diag.D3` | Enum types for classified states | `diagnostic_surface_charter.md` |
| `diag.D4` | Classifications computed by engine | `diagnostic_surface_charter.md` |
| `diag.D5` | No duplicate fields across tiers | `diagnostic_surface_charter.md` |
| `diag.D6` | Units in field names | `diagnostic_surface_charter.md` |

### §IV. Source and Render Metadata (SR1–SR7)

| ID | Law | Home |
|---|---|---|
| `diag.SR1` | Source and Render are orthogonal truths | `diagnostic_surface_charter.md` |
| `diag.SR2` | SourceMetadata fields | `diagnostic_surface_charter.md` |
| `diag.SR3` | RenderMetadata fields | `diagnostic_surface_charter.md` |
| `diag.SR4` | RenderFidelity tiers enumerated | `diagnostic_surface_charter.md` |
| `diag.SR5` | Bit-depth fabrication forbidden | `diagnostic_surface_charter.md` |
| `diag.SR6` | Marketing quality labels forbidden | `diagnostic_surface_charter.md` |
| `diag.SR7` | Negotiated Bluetooth codec is not surfaced | `diagnostic_surface_charter.md` |

### §V. Fidelity Classification (F1–F5)

| ID | Law | Home |
|---|---|---|
| `diag.F1` | Fidelity computation (brutally pure function) | `diagnostic_surface_charter.md` |
| `diag.F2` | Fidelity algorithm (seven tiers) | `diagnostic_surface_charter.md` |
| `diag.F3` | BIT_PERFECT reachability | `diagnostic_surface_charter.md` |
| `diag.F4` | Stage applicability | `diagnostic_surface_charter.md` |
| `diag.F5` | Classification purity | `diagnostic_surface_charter.md` |

### §VI. Threading Contract (Th1–Th5)

| ID | Law | Home |
|---|---|---|
| `diag.Th1` | Static/periodic/event threads | `diagnostic_surface_charter.md` |
| `diag.Th2` | StateFlow is the publication mechanism | `diagnostic_surface_charter.md` |
| `diag.Th3` | Coordinator single-thread events | `diagnostic_surface_charter.md` |
| `diag.Th4` | Snapshot assembly does not block | `diagnostic_surface_charter.md` |
| `diag.Th5` | Periodic atomicity | `diagnostic_surface_charter.md` |

### §VII. Device Diagnostics (Dev1–Dev3)

| ID | Law | Home |
|---|---|---|
| `diag.Dev1` | Scanner truth only | `diagnostic_surface_charter.md` |
| `diag.Dev2` | Fallback truth labeled | `diagnostic_surface_charter.md` |
| `diag.Dev3` | vendorId/productId at scan time | `diagnostic_surface_charter.md` |

### §VIII. Transport Diagnostics (Tr1–Tr4)

| ID | Law | Home |
|---|---|---|
| `diag.Tr1` | Structured JNI long[] diagnostics | `diagnostic_surface_charter.md` |
| `diag.Tr2` | Index constants single source | `diagnostic_surface_charter.md` |
| `diag.Tr3` | Error strings separate | `diagnostic_surface_charter.md` |
| `diag.Tr4` | JNI diagnostics not consumer APIs | `diagnostic_surface_charter.md` |

### §IX. Unified Playback Diagnostics (U1–U3)

| ID | Law | Home |
|---|---|---|
| `diag.U1` | PlaybackDiagnostics is the single observable | `diagnostic_surface_charter.md` |
| `diag.U2` | Trial report = serialization | `diagnostic_surface_charter.md` |
| `diag.U3` | RunnerState derived from engine state | `diagnostic_surface_charter.md` |

### §X. Consumer Contract (C1–C3)

| ID | Law | Home |
|---|---|---|
| `diag.C1` | Consumers observe, never query | `diagnostic_surface_charter.md` |
| `diag.C2` | UI projection only | `diagnostic_surface_charter.md` |
| `diag.C3` | Debug consumer reads all fields | `diagnostic_surface_charter.md` |

### §XII. Evolution Law (E1–E3)

| ID | Law | Home |
|---|---|---|
| `diag.E1` | New fields need named consumer | `diagnostic_surface_charter.md` |
| `diag.E2` | Fields not removed without deprecation | `diagnostic_surface_charter.md` |
| `diag.E3` | Charter governs future diag changes | `diagnostic_surface_charter.md` |

### §XIV. Export Surface Doctrine (X1)

| ID | Law | Home |
|---|---|---|
| `diag.X1` | Silence Is Data (export names every field) | `diagnostic_surface_charter.md` |

---

## §4. queue_charter.md — Queue Layer Sub-Charter

Home: `queue_charter.md`. Each row names the law and its home file; the home file carries the operative text and governs on any difference.

### Architectural Laws (L1–L3)

| ID | Law | Home |
|---|---|---|
| `queue.L1` | Queue coordinator above PlaybackCoordinator | `queue_charter.md` |
| `queue.L2` | Queue coordinator is a pure state machine | `queue_charter.md` |
| `queue.L3` | Pre-warm is pipeline-only | `queue_charter.md` |

### Queue Data Model (Q1–Q10)

| ID | Law | Home |
|---|---|---|
| `queue.Q1-Q9` | Queue data model (grouped, not enumerated) | `queue_charter.md` |
| `queue.Q10` | A shuffle under WIDE or HERETICAL with crossfade on is arranged by tempo | `queue_charter.md` |

### Transition Policy (TP1, TP2, TP4)

| ID | Law | Home |
|---|---|---|
| `queue.TP1` | TransitionPolicy values | `queue_charter.md` |
| `queue.TP2` | PREWARMED_HARD_CUT is the honest name | `queue_charter.md` |
| `queue.TP4` | Transport cycles every transition (superseded for same-regime transitions by the §TR6 drain-swap and the §T14 cut) | `queue_charter.md` |

### Transition Regime (R1–R3)

| ID | Law | Home |
|---|---|---|
| `queue.R1` | Continuous transition only within same render regime | `queue_charter.md` |
| `queue.R2` | TransitionFeasibility computed in pre-warm | `queue_charter.md` |
| `queue.R3` | Mode change increments generation | `queue_charter.md` |

### Generation (G1–G3)

| ID | Law | Home |
|---|---|---|
| `queue.G1` | Generation validated before commit (governing law) | `queue_charter.md` |
| `queue.G2` | Coordinator increments; ops self-cancel | `queue_charter.md` |
| `queue.G3` | Generation is monotonic AtomicLong | `queue_charter.md` |

### Prewarm (P1, P2, P4, P5)

| ID | Law | Home |
|---|---|---|
| `queue.P1` | PrewarmContext sealed type | `queue_charter.md` |
| `queue.P2` | PrewarmContext carries generation | `queue_charter.md` |
| `queue.P4` | PREWARM_THRESHOLD_FRAMES engineering-derived | `queue_charter.md` |
| `queue.P5` | TransitionFeasibility in pre-warm | `queue_charter.md` |

### Skip (S1–S3)

| ID | Law | Home |
|---|---|---|
| `queue.S1-S2` | Newest-intent skip; skip increments generation | `queue_charter.md` |
| `queue.S3` | Mandatory rapid-skip tests | `queue_charter.md` |

### Diagnostics (D1–D3)

| ID | Law | Home |
|---|---|---|
| `queue.D1` | QueueSnapshot in event-driven tier | `queue_charter.md` |
| `queue.D2` | TrackTransitionEvent on dedicated SharedFlow | `queue_charter.md` |
| `queue.D3` | Event before snapshot ordering | `queue_charter.md` |

### Crossfade Foundation (C1–C3)

| ID | Law | Home |
|---|---|---|
| `queue.C1-C3` | Crossfade foundation (grouped) | `queue_charter.md` |

### Named Transitions (T11–T13)

| ID | Law | Home |
|---|---|---|
| `queue.T11` | Hard cut commit point | `queue_charter.md` |
| `queue.T12` | Render domain convergence | `queue_charter.md` |
| `queue.T13` | Silence is data | `queue_charter.md` |

### Fifth Amendment — Drain-Swap Doctrine (TR6)

| ID | Law | Home |
|---|---|---|
| `queue.TR6` | SOURCE_SWAP deferred-commit, single phase | `queue_charter.md` |
| `queue.TR6(a)` | Single-phase causal commit | `queue_charter.md` |
| `queue.TR6(b)` | Audible-boundary Phase B | `queue_charter.md` |
| `queue.TR6(c)` | Sealed Witness integrity at drain-swap boundary | `queue_charter.md` |
| `queue.TR6(d)` | Resampler reconfiguration at drain-swap | `queue_charter.md` |
| `queue.TR6(e)` | Truthful cadence | `queue_charter.md` |
| `queue.TR7` | T14 single-flight build tracker | `queue_charter.md` |
| `queue.TR8` | Phase B non-cancellable commit | `queue_charter.md` |
| `queue.TR9` | T14 session generation trackers | `queue_charter.md` |

### Sixth Amendment — Synchronous Crossing Doctrine (T14, T15, CP1–CP4)

| ID | Law | Home |
|---|---|---|
| `queue.T14` | Transport-continuous immediate cut | `queue_charter.md` |
| `queue.T14(b)` | Resampler reconfiguration (immediate cut) | `queue_charter.md` |
| `queue.T14(c)` | The skip fade | `queue_charter.md` |
| `queue.T15` | Cut-primitive thread ownership | `queue_charter.md` |
| `queue.T15(a)` | Handshake discipline | `queue_charter.md` |
| `queue.T15(b)` | Cut-primitive body | `queue_charter.md` |
| `queue.T15(c)` | Post-suspension generation invariant | `queue_charter.md` |
| `queue.CP1` | The cut request and its three results | `queue_charter.md` |
| `queue.CP2` | Two-slot observability | `queue_charter.md` |
| `queue.CP3` | The commit-pending window | `queue_charter.md` |
| `queue.CP4` | Stop-path drain | `queue_charter.md` |

### Position Duality (PS1–PS7)

| ID | Law | Home |
|---|---|---|
| `queue.PS1` | Single pending slot | `queue_charter.md` |
| `queue.PS2` | Extend on commit, never on prepare | `queue_charter.md` |
| `queue.PS3` | Capture, clear, invoke | `queue_charter.md` |
| `queue.PS4` | Pacing thread sanctity | `queue_charter.md` |
| `queue.PS5` | Decoder truth for duration | `queue_charter.md` |
| `queue.PS6` | Position duality | `queue_charter.md` |
| `queue.PS7` | Engine owns track duration truth | `queue_charter.md` |

---

## §5. library_charter.md — Library Layer Sub-Charter

Carves Library-layer concerns from engine concerns — playlist persistence, Library view dedup, and resolver fallthrough. Home: `library_charter.md` (preamble, §I Purpose, §II Doctrinal Foundation, §III Laws, §IV Acceptance, §V Evolution); the home file carries the operative text and governs on any difference.

### §III. Laws (`library`)

| ID | Law | Home |
|---|---|---|
| `library.L1` | Playlist entries are user-authored facts | `library_charter.md` |
| `library.L2` | Identity-key composite delimiters | `library_charter.md` |
| `library.L3` | Albums group by what the tags witness | `library_charter.md` |

---

## §5a. threading_charter.md — Engine Thread Contract Sub-Charter

Carves engine-side thread-binding from snapshot-publication threading. Home: `threading_charter.md`; the home file carries the operative text and governs on any difference. Coexists with `diag.Th[N]` in the diagnostic surface charter without collision (`diag.Th` governs *publication authority by snapshot tier*; `tc.Th` governs *call-site admission by thread*).

### §III. Laws (`tc`)

| ID | Law | Home |
|---|---|---|
| `tc.Th1` | Main-thread admission | `threading_charter.md` |
| `tc.Th2` | Off-main-thread admission | `threading_charter.md` |
| `tc.Th3` | Historical gap (reserved) | `threading_charter.md` |
| `tc.Th4` | Named-thread admission | `threading_charter.md` |
| `tc.Th5` | Multi-thread entry with synchronization | `threading_charter.md` |

---

## §5b. jni_fd_ownership_charter.md — JNI FD Ownership Sub-Charter

Carves file-descriptor ownership semantics at the JNI boundary from the broader JNI bridge surface. Scope is FD ownership only; broader JNI-bridge doctrine (threading, exception propagation, signature stability, handle-registry single-ownership) is out of scope and reserved for future sub-charters under the `jni` namespace prefix. Home: `jni_fd_ownership_charter.md`; the home file carries the operative text and governs on any difference.

### §III. Laws (`jni.fd`)

| ID | Law | Home |
|---|---|---|
| `jni.fd1` | Ownership transfers at entry | `jni_fd_ownership_charter.md` |
| `jni.fd2` | Native closes on every return path | `jni_fd_ownership_charter.md` |
| `jni.fd3` | Pre-entry reclaim at the bridge hook | `jni_fd_ownership_charter.md` |
| `jni.fd4` | No Kotlin touch after detach | `jni_fd_ownership_charter.md` |
| `jni.fd5` | Cross-process transfer via Binder | `jni_fd_ownership_charter.md` |

---

## §5c. Ids defined in the other public law files

These ids are defined in their home files and are not mirrored here; each home file carries the operative text.

| ID | Law | Home |
|---|---|---|
| `arch.DSP.6` | The chain is not bent for older hardware | `architecture.md` |
| `arch.PC.1` | A call pauses playback under every policy | `architecture.md` |
| `arch.SCH.1` | Schema versions bump at release tags only | `architecture.md` |
| `arch.DM1` | Authored downmix: severity | `architecture.md` |
| `arch.DM2` | Authored downmix: shape | `architecture.md` |
| `arch.DM3` | Authored downmix: naming | `architecture.md` |
| `arch.DM4` | Authored downmix: witness floor | `architecture.md` |
| `arch.DM5` | Authored downmix: confession | `architecture.md` |
| `registry.L7` | Inset-honest calibration | `ui_canonical_registry.md` |
| `registry.L9` | No content is cut off | `ui_canonical_registry.md` |
| `registry.L10` | Gated controls stay in place | `ui_canonical_registry.md` |
| `registry.L11` | Vertical-list cardinality overflow | `ui_canonical_registry.md` |
| `registry.L12` | One lock base | `ui_canonical_registry.md` |
| `registry.V6` | The Codex is whole, in the orthodox creed's voice | `ui_canonical_registry.md` |
| `geometric.VI.1` | The fidelity readout is never cut | `geometric_canon.md` |
| `geometric.VIII.1` | The Luminous visuals are a visualizer, not an instrument | `geometric_canon.md` |

---

## §6. Doctrinal Homes of Key Phrases

### "Policy precedes runtime"
- **Canonical home:** `charter.§I.2`. NOT a numbered law. NOT in the T-namespace.
- **Scope:** session-build structural decisions only — Fidelity Policy (four USB-engine values), DSD Transport Override, source admission policy, DVC master enable. DSP configuration is live dynamic state, not policy in this sense.
- **Reinforced by:** `diag.F1` (fidelity computed reactively), `queue.TP4`.

### "Render fidelity" / "fidelity badge"
- **Type definition:** `diag.SR4` (seven tiers: BP / DA / LP / LP_ATT / DSP_ACTIVE / DSP_ACTIVE_ATT / DSD_MODULATED).
- **Computation:** `diag.F1` (reactive, brutally pure function of `ClassificationInputSnapshot`).
- **Algorithm:** `diag.F2` (iterates `dspChain`; mere instantiation = active; pure function of StructuralTruth).
- **Reachability:** `diag.F3` (BIT_PERFECT via integer bypass and DSD Native).

### "Apply Now" / "reservoir-drain"
- **Canonical home:** `charter.D5` — Apply Now is a reservoir-drain mechanic, not a state-synchronization mechanic.

### "Two-tier truth" / "Structural vs Dynamic"
- **Defined as:** `diag.T1` (structural and dynamic sub-tiers) + `diag.T4` (independent publication allowed, independent classifier consumption forbidden) + `diag.T5(b)` (unified `ClassificationInputSnapshot` mandatory for fidelity computer).

### "Mere instantiation = DSP is active"
- **Canonical home:** `diag.F2`. Master-enable state projected into `dspChain` membership at hot-swap commit time. Stage-in-chain ⟺ stage-active. The classifier never reads the dynamic sub-tier.

### Seven fidelity tiers
- **Defined at:** `diag.SR4`. DIGITALLY_ATTENUATED is structurally unreachable but remains a defined slot.

### "Contained heresy" (DVC under BP)
- **Canonical home:** `charter.B7`.
- Every other DSP master toggle is gated by the Alteration Forbidden dialog pattern under BIT_PERFECT.

---

## §7. Cross-Namespace Observations

**Charter ↔ Diagnostic Surface:**
- `diag.T1` operationalizes `charter.§I.7` (Diagnostics are part of the design) and `charter.§I.2` (Policy precedes runtime).
- `diag.F1` enforces `diag.T5(b)` (unified snapshot atomicity) and `diag.F5` (Classification Purity). The classifier's structural inputs are session-build-captured, honoring `charter.§I.2`'s structural-policy sense.
- `diag.T4` and `diag.T5` enforce separation between static-tier data (charter A1–A4, policy/transform output) and runtime pacing data (charter D1–D4 session laws).

**Charter ↔ Queue:**
- `queue.G1` (validate immediately before commit) operationalizes `charter.B1` (Admission explicit) and `charter.D4` (Result truth must agree with emitted work).
- `queue.TP2` (PREWARMED_HARD_CUT keeps transforms in pre-warm) implements `charter.C1` (Transforms are source-side only).
- `queue.T12` (Render Domain Convergence) explicitly cites `charter.§I.1` ("Build for truth, not convenience").

**Diagnostic Surface ↔ Queue:**
- `queue.D1` (QueueSnapshot in event-driven tier) is the queue's instance of `diag.T3`.
- `queue.G1` (validate before commit) enforces `diag.T5` (snapshot atomicity) at the queue boundary.
- `diag.Tr4` (JNI diagnostics not consumer APIs) keeps queue diagnostic surfaces honest.

---

## §8. Known Gaps, Ambiguities, and Oddities

### Missing or grouped laws

1. **`queue.Q1`–`queue.Q9`** — referenced as a group but not individually enumerated. Source: original Queue Layer design document.
2. **`queue.TP3`** — not defined in the file. Possibly retired without deprecation note.
3. **`queue.P3`** — not enumerated.
4. **`queue.S1`/`queue.S2`** — grouped as a single statement.
5. **`queue.C1`/`queue.C2`/`queue.C3`** (Crossfade Foundation) — grouped as a single statement.

### Naming oddities

7. **T-prefix collision:** `diag.T*` means "Tier". `queue.T*` means "Transition", and so do `TRANSITION_CHARTER` T1–T11. T11 names a law in both `queue_charter.md` (`queue.T11`, Hard cut commit point) and `TRANSITION_CHARTER.md` (T11, Policy Deferral), and `TRANSITION_CHARTER` T1–T5 share their numerals with `diag.T1`–`T5`. Always cite with file prefix.
8. **`diag.Th3` "Closes F2"** — names the finding closed in diag §XV ("F2 closed — coordinator threading declared and enforced"), not `charter.F2` or `diag.F2`.
9. **Bare "Law T4":** the label at `TRANSITION_CHARTER` T11's heading (Policy Deferral). The same bare label is cited by `queue.PS5` ("consistent with Law T4") and by `architecture.md` at `TransportConfig` ("static config settled at session assembly"). `diag.T4` (Tiers do not collapse) is a different law. The citing texts do not say which law each bare cite names.
10. **Bare TR labels:** `TRANSITION_CHARTER` names Law TR1 and Law TR3 as the heading labels of its T4 and T3. The queue charter's TR laws are §TR6–§TR9; no TR1–TR5 law stands in `queue_charter.md`.
11. **B-prefix collision:** `charter.B*` (Policy) and `BUFFER_INGRESS_CHARTER` B1–B12 are distinct laws. The buffer charter's former labels (see its ID index) are its own.
12. **L- and U-prefix collisions:** `queue.L1`–`L3`, `library.L1`–`L3` and `registry.L*` are distinct laws; so are `diag.U1`–`U3` and `ui.U1`–`U2`.
13. **WL-10:** cited by `charter.md` §XI and `bounded_egress_paths.md` Path VI as the LAN-only wall; it is defined in no public law file.

### Retired and reserved IDs

Each law file's own text or ID index lists its retired and reserved IDs. `charter` B4 and B5 are recorded as reserved only in this compendium's namespace map. This compendium retired `I-PERSIST-AFTER-SUCCESS`, superseded by `WL-HVC-P1`.

---

## §10. Policy Law Invariants (WL namespace)

Named invariants declared by individual changes. These supplement
the charter laws above; they bind the classifier, ranker, and policy-gate layers.

---

**WL-SB1 — Sourced Byte (Foundational)**

On the Bit-Perfect path during audio playback, every wire byte must be one
of: (i) a source audio byte or a deterministic transform thereof from the
enumerated list — **identity, channel transpose, channel duplication, and
LSB↔MSB bit reversal within a byte**; (ii) a deterministic zero byte filling
structurally-allocated container padding required by the declared container
width; or (iii) transport-class framing below the byte-sink abstraction
(USB ISO packet headers, SOFs, sync words, UAC2 alt-setting metadata emitted
by the kernel/USB stack, not by the Engine's byte sink). Any byte failing
all three categories is host-invented content forbidden on the Bit-Perfect
path.

The enumerated source-transform list is closed. Additions require explicit
Codex Entry XXI amendment.

**Scope:** the doctrine applies to audio-bearing bytes. Silence emitted
during pauses, drain-swap gaps, or pre-roll lock-acquisition is non-audio
fill and is outside scope; the Sealed Witness does not audit these bytes.

**DoP is not bit-perfect (Foundational)**: DoP writes marker bytes into every frame that are not source content, so no DoP stream is admitted on the Bit-Perfect path.

**No authored downmix runs inside bit-perfect (Foundational)**: a downmix, by the maker's coefficients or any other, computes sample values the source did not contain, so it is outside the closed transform list above and is never admitted on the Bit-Perfect path.

*Peer doctrine to `WL-FC1` (Faithful Container 24-in-32). Descends from
Charter §I.1 ("Declare transformations explicitly").*

---

**WL-FC1 (Foundational)**

`RegimeClassifier` admits a DAC alt-setting under BIT_PERFECT when the source is 24-bit
AND the DAC alt satisfies at least one of the following cases (disjunctive admission):

- **(a) Tight-pack:** `bitResolution == sourceBitDepth` AND `subslotSize == sourceBitDepth/8`.
  The polite-spec path (TC44Grip, UGREEN CM720). Any bit-depth.
- **(b) Case A — spec-compliant 24-in-32 container expansion (WL-FC1):** `sourceBitDepth == 24`
  AND `bitResolution == 24` AND `subslotSize == 4` AND inferred `payloadFormat == S24_IN_32` —
  MSB-justified per UAC2 §2.3.1.7.1. The FiiO Q13 / spec-compliant wide-container fleet path.
- **(c) Case B — container-width-reporting DAC (WL-FC1b) (Foundational):** `sourceBitDepth == 24` AND
  `bitResolution == 32` AND `subslotSize == 4`. Admits DAC firmware that reports
  `bBitResolution=32` (container width) rather than the UAC2 §2.3.1.7.1 spec-mandated
  `bBitResolution=24` (effective bit depth), AND also admits legitimately 32-bit-capable alts
  playing 24-bit content. The source-driven `sourceBitDepth == 24` clause is the load-bearing
  guard; 16-bit and 8-bit sources on the same alt shape are refused. When Case B fires, the
  classifier applies a **two-seam effective-format correction**:
    - Seam 1 (candidate-level, before ranking): `payloadFormat` rewritten to `S24_IN_32`.
      `profile.bitResolution=32` is preserved through ranking (the ranker sort does not
      consume `bitResolution`).
    - Seam 2 (construction-site, after ranking): `TransportRegime.bitResolution` and
      `StreamSpec.bitResolution` overridden to `24` (source-driven effective depth).
      `TransportRegime.descriptorBitDepth` is PRESERVED at `32` (descriptor truth) for
      `diag.Dev1` compliance. Here the `descriptorBitDepth` field
      diverges from `bitResolution`.

**Policy scope of the override (WL-FC1b-FIX1) (Foundational):** the disjunctive admission predicate AND the
two-seam override apply **only** under `FidelityPolicy.BIT_PERFECT`. Both seams are
structurally confined to the BP-only block in `RegimeClassifier.classify()`; non-BP
policies (`SOURCE_MATCHING`, `WIDE`) traverse `admissionResult.admitted` directly with
admission-inferred `payloadFormat` and the descriptor's native `bitResolution`. Seam 2 is
gated by the structural invariant `isCaseB ↔ winner.payloadFormat == S24_IN_32`, enforced
via a `winner.payloadFormat == PayloadFormat.S24_IN_32` clause on the construction-site
predicate so the override cannot leak into non-BP policies and produce an inconsistent
`(S32_LE, bitResolution=24)` `StreamSpec`. The `PcmPacker.kt` validator's law
(`payloadFormat == S32_LE → bitResolution == 32; payloadFormat == S24_IN_32 →
bitResolution == 24`) is honored across all fidelity policies.

WL-FC2 (Faithful Container Part 2) extends the same BP-only scope to Case C and Case D (16-bit source on 24-bit / 32-bit alts, MSB-justified zero-pad transport). SOURCE_MATCHING and WIDE on any Faithful Container family descriptor continue to produce admission-native representation — no effective-depth correction across the entire family.

All cases satisfy the two-property test: (1) **sample-value preservation** — audible bits
reach the DAC byte-identical to the source, with no arithmetic alteration; (2) **format-class
preservation** — PCM source → PCM wire → PCM DAC, no class crossing. Container expansion is
**bounded to 24-in-32 (WL-FC1/WL-FC1b) and 16-in-N (WL-FC2 Case C/Case D)**; 8-in-N is
deferred. See WL-FC2 entry below. Class-crossing transports (e.g. DoP) are NOT admitted
under BIT_PERFECT and are NOT a doctrinal precedent.

Anchored at:
- `RegimeClassifier.kt` — disjunctive predicate (`isContainerExpansionPermissiveCaseA` /
  `isContainerExpansionPermissiveCaseB`); candidate-level Seam 1 override; construction-site
  Seam 2 override with KDoc (`isCaseB` / `effectiveBitResolution`)
- `FidelityPolicy.kt` — BIT_PERFECT KDoc (three transport classes declared, Case A + Case B)
- `RegimeRanker.kt` — class KDoc + `rankBitPerfect` KDoc (Case B precondition)
- `TransportRegime.kt:descriptorBitDepth` — field KDoc (WL-FC1b divergence declared)

---

### WL-FC2 — Faithful Container Part 2 (Foundational)

**Scope:** Extends the Faithful Container family to 16-bit sources encountering DACs that
advertise only 24-bit or 32-bit alternate settings (e.g. Red Book CD FLAC on a 24-bit-only DAC).
Applies under `FidelityPolicy.BIT_PERFECT` only. The two-seam override structure is identical
to WL-FC1b. All non-BP paths (WIDE, SOURCE_MATCHING) are unaffected.

**Two admission cases in the disjunctive predicate:**

- **Case C** (`sourceBitDepth==16 ∧ bitResolution==24 ∧ subslotSize==3`): 16-bit source packed
  MSB-justified in a 3-byte (24-bit) container per UAC2 §2.3.1.7.1. Wire bytes: `[0x00, lo, hi]`.
  Seam 1 rewrites `payloadFormat S24_3LE→S16_IN_S24_3LE`. Seam 2 overrides `bitResolution 24→16`.
  `gainShiftBits()=8` (lower 8 bits zeroed after DVC gain multiply).

- **Case D** (`sourceBitDepth==16 ∧ bitResolution∈{24,32} ∧ subslotSize==4`): 16-bit source packed
  MSB-justified in a 4-byte subslot per UAC2 §2.3.1.7.1. Wire bytes: `[0x00, 0x00, lo, hi]`.
  Identical wire bytes regardless of descriptor `bitResolution` (24 or 32). Seam 1 rewrites
  `payloadFormat →S16_IN_4BYTE_SUBSLOT`. Seam 2 overrides `bitResolution→16`. `descriptorBitDepth`
  preserves the descriptor's declared value (24 or 32) for `diag.Dev1` compliance.
  `gainShiftBits()=16` (lower 16 bits zeroed after DVC gain multiply).

**Types:**
- `AdmissionCase` enum: `TIGHT_PACK`, `CASE_A`, `CASE_B`, `CASE_C`, `CASE_D`, `NATIVE`.
  Non-null on every `TransportRegime`; `NATIVE` is the explicit sentinel for all non-Faithful-Container
  admission paths (WIDE/SOURCE_MATCHING native, DSD-RAW, DoP, tight-pack outside the family).
- `TransportRegime.realizedCase: AdmissionCase` — populated by `RegimeClassifier` at all three
  construction sites; propagated through `RegimeSelectionSnapshot.realizedCase: AdmissionCase?`
  (null when Rejected) to the `DiagAltManifest` composable in `AdvancedDiagnosticsScreen.kt`.
- Two `PayloadFormat` values: `S16_IN_S24_3LE` (Case C), `S16_IN_4BYTE_SUBSLOT` (Case D).

Anchored at:
- `RegimeClassifier.kt` — Cases C and D predicates; Seam 1 rewrites; Seam 2 `isCaseC`/`isCaseD`
  predicates; `realizedCase` derivation and population at all three `TransportRegime(...)` sites
- `PayloadFormat.kt` — `S16_IN_S24_3LE`, `S16_IN_4BYTE_SUBSLOT` KDocs
- `AdmissionCase.kt` — the enum
- `TransportRegime.kt` — `realizedCase: AdmissionCase` field KDoc
- `RegimeSelectionSnapshot.kt` — `realizedCase: AdmissionCase?` field; population in `from()`
- `BytePassthroughFormatter.kt` — exhaustive `formatWithPadding` (no `else`); Cases C and D arms
- `NativeUsbByteSink.kt` — exhaustive `gainShiftBits()` (no `else`); Cases C and D arms
- `PcmPacker.kt` — `packS16InS24_3LE`, `packS16In4ByteSubslot` methods; validator arms
- `AdvancedDiagnosticsScreen.kt` — `DiagAltManifest` composable (Vigilant Manifest)
- `app/src/main/java/com/voxmachinaaudio/player/engine/regime/RegimeAdmissionFilter.kt::inferPayloadFormat` — producer-side WL-FC family token prohibition

---

### arch.DSP.1(c) — The room's decay is played out

Home: `architecture.md`, §DSP Chain Configuration Contract, `arch.DSP.1(c)(v)` ("The room's decay is played out at the end of a stream"). The home file carries the operative text and governs on any difference.

---

## §ui — UI canon

These laws govern Compose UI surfaces that interact with the Skia/HWUI/Vulkan render pipeline. The Adreno Vulkan driver mishandles certain provocations; the driver bug is vendor-side, and these laws govern the provocations Vox is permitted to hand it.

### §ui.U1 — Compose Canvas zero-size resilience

Any `Canvas` draw operation that consumes a runtime canvas dimension (`size.width`, `size.height`, `DrawScope.size.*`) as a divisor MUST guard against zero, OR algebraically eliminate the divide-by-canvas-size pattern at the call site.

**Canonical fix patterns:**
1. Algebraic simplification: `(w * p / points) / w * Nf * PI` ⇒ `(p / points) * Nf * PI`. Removes the hazard class entirely.
2. Defensive zero-size early-return: `if (size.width <= 0f || size.height <= 0f) return@Canvas` at the head of the Canvas lambda. Belt-and-braces.

**Anchored at:** `AmbientStyleProcedural.kt` (seven Canvas lambdas, all seven guarded; every remaining divide is by a guarded canvas size or a constant).

### §ui.U2 — `graphicsLayer` / `RenderEffect` is layer promotion

Any `Modifier.graphicsLayer { }` block with a non-default property — clip toggle, alpha, scale, rotation, translation, render effect, blur, shape, compositing strategy — forces RenderNode materialization. So does `Modifier.blur(radius)` on API ≥ 31, which is implemented as `RenderEffect.createBlurEffect`. Each materialized RenderNode adds one `vkBeginCommandBuffer` call per frame and an additional `VkImage` framebuffer.

Two specific prohibitions follow:

**(a)** `graphicsLayer { }` MUST NOT be used as a workaround for layout containment. If geometry needs to draw past a Canvas's measured bounds, the correct fix is to extend the Canvas's parent extent, not to disable the layer's clip via `clip = false`. Layer-escape geometry combined with framebuffer-extent mismatch is a documented Adreno Vulkan crash class.

**(b)** `Modifier.blur(radius)` MUST NOT be stacked with a separate `.graphicsLayer { alpha = ... }`. The naive chain `.blur(r).graphicsLayer { alpha = a }` produces two nested RenderNodes; under track-boundary crossfade with multiple AsyncImage layers live, this is sufficient to provoke Adreno Vulkan SIGSEGV. Collapse into a single `graphicsLayer { renderEffect = BlurEffect(r, r, TileMode.Clamp); alpha = a; clip = true; shape = RectangleShape }` block — all four properties co-located. (`clip = true` and `shape = RectangleShape` mirror `Modifier.blur`'s internal `BlurredEdgeTreatment.Rectangle` default; omitting them produces a behavioral delta.)

**Anchored at:** `AmbientStyleProcedural.kt::TopographicAmbient` (no `clip = false`; its geometry stays inside the box, and while the controls are collapsed it continues below the box only through `ambientTopFence`'s plain draw clip, with no `graphicsLayer`); `AmbientStyleBlur.kt::blurredAlphaLayer` extension (V3 — four-property collapse at its call sites: `CantorDissolution`, the Now Playing `ChartaReveal` and rack-focus art, and `AlbumDetailScreen`; the Blur, Dual Parallax and Prismatic ambients pre-blur at decode instead).

---

## §sanctum — Sanctum Surface Doctrine

These laws govern how the Codex and Sanctum surfaces derive their **earned-progress reveal/unlock state**, so that progress a listener has earned survives a cross-device restore.

### §sanctum.SF1 — Reveal-Gate Carriage

A codex or Sanctum **reveal/unlock gate** MUST derive its earned-progress state from a fact the Sanctum manual archive (`.vox-annal`) carries — a row in one of the three archived tables (`sanctum_events`, `sanctum_relic_art`, `sanctum_song_witness`) — **or** from presence-structural state (§sanctum.SF2). It MUST NOT derive an earned-progress reveal from an **device-local DataStore preference**: the archive carries zero DataStore keys, so such a gate silently re-locks on cross-device restore even when the listener's progress is intact in the carried record.

Reactive derivation follows the established EXISTS→`Flow<Boolean>` precedent (`SanctumEventDao.codexXxviiReadFlow`; `auguryUnlockedFlow`). Where an earned event is currently recorded only as a DataStore latch, the change that surfaces it MUST mint a carried one-shot row (sibling to `codex_xxvii_read`) and derive the gate from that row.

### §sanctum.SF2 — Compliance classes and the presence-structural tripwire

Exactly two classes of reveal-gate source are admissible:

1. **Carried-fact** — the gate reads a row in one of the three archived tables. Self-sufficient across devices. (Heretika Frontispiece-gate-2 / `codex_xxvii_read`; Heretika I–VI / `heretical_completion` count; Auguries Vouchsafed / `augury_unlock`.)
2. **Presence-structural** — the gate reads a device-local sentinel the archive does NOT carry (e.g. `sanctum_unlocked`), admissible **only** where that sentinel is guaranteed true wherever the restore altar is reachable, because the backup/restore controls live behind the very gate that sets the sentinel. (Sanctum Anamnesium / `sanctumUnlocked`; Heretika Frontispiece-gate-1 / `sanctumUnlocked`.) The presence-structural class is accepted as guaranteed for `sanctumUnlocked`; no pre-hardening.

**TRIPWIRE.** Presence-structural compliance is a *dependency*, not a guarantee. If the archive controls are ever relocated out from behind the enabling gate, every presence-structural reveal silently becomes a leak and MUST be re-derived from a carried fact (§sanctum.SF1). Any change that moves the archive controls carries this re-derivation as a deliverable.

A discovery/trace latch that is **not** itself a gate to the restore altar (e.g. the Reaching Hand sigil-trace `reliquariumUnlocked`, or its twelve-dot discovery bitmap) is NOT presence-structural and falls squarely under §sanctum.SF1: it must be carried, or the chamber re-locks on restore.

### §sanctum.SF3 — Sentinel-vs-record split

Anchors the standing decision:

- Device-local **SENTINELS** — `sanctum_unlocked.preferences_pb` and any sibling discovery-state DataStore (e.g. `reliquarium_state`) — are excluded from Android Auto Backup by decree (`backup_rules.xml`, `data_extraction_rules.xml`). *The Sanctum waits for the new hand.*
- The carried **RECORD** is the `sanctum_events` event-log spine plus the `sanctum_relic_art` / `sanctum_song_witness` witness tables.
- The record-survival mechanism is **manual SAF Export/Import** (`.vox-annal`), NOT Auto Backup.

Every future codex/heretika reveal gate records its source and class.

**Anchored at:**
- `MainActivity.kt` — the `CodexRoute` function (`auguryUnlockedFlow` wiring; `firstAuguryFiredFlow`).
- `SanctumEventDao.kt` — `auguryUnlockedFlow()` (carried-fact source) + the `codexXxviiReadFlow()` precedent.
- `SanctumPreferenceStore.kt` — "Backup posture" KDoc (sentinel-vs-record split; device-local exclusion).

---

## §hvc — HVC Volume Persistence Invariants

Named invariants governing the HVC hardware-volume-control persistence gate in
`PlaybackService`. Declared in the `WL` namespace alongside §10 policy invariants.

---

**WL-HVC-P1 — I-PERSIST-USER-INTENT**

The persisted HVC setpoint reflects the user's last **intended** value — the surviving
(non-coalesced) gesture — independent of whether any individual USB SET_CUR transfer
reached the DAC. Wire-coalescing applies to the SET_CUR dispatch (at most one
transfer per gesture burst); it does not gate persistence.

Concretely: `persistHvcVolume` is invoked when `HvcGestureOutcome.survived == true`
(the gesture was not coalesced), regardless of `HvcGestureOutcome.dispatched` (which
records only whether the wire transfer was attempted). A survivor whose transfer was
blocked by a latched STALL-suppressor or a null guard still carries `survived = true`
and the persist fires. The engine re-pushes the persisted value on next attach
(`dispatchHvcFirstAttach`), so the eventual wire value converges without any additional
machinery.

**Anchored at:**
- `PlaybackService.kt` — `HvcGestureOutcome.survived` field; both persist gates in
  `onAdjustVolume` (rocker) and `dispatchHvcSetCurFromSettings` (slider); KDoc on
  `HvcGestureOutcome`, `persistHvcVolume`, `dispatchHvcGestureCoalesced`, and
  `dispatchHvcSetCur`.
- `SettingsViewModel.kt` — `setHvcVolumeDb` KDoc.
- `DispatchHvcSetCurReturnContractTest.kt` — bug-closing test: survivor with
  `dispatched = false` → persist fires.

---

**WL-HVC-P2 — I-COALESCED-GESTURE-NO-PERSIST**

A coalesced gesture — one superseded by a newer gesture while its SET_CUR was in flight —
does **not** update the persisted setpoint. Signalled by `HvcGestureOutcome.survived == false`
(set by the coalesced-bail branch of `dispatchHvcGestureCoalesced`). The survivor of the
gesture burst will persist its own intent under WL-HVC-P1: one persist per burst, at the
survivor. Both invariants operate on `HvcGestureOutcome` fields; they are disjoint by
construction (`survived = false` implies `dispatched = false` in the coalesced branch).

**Anchored at:**
- `PlaybackService.kt` — coalesced-bail branch of `dispatchHvcGestureCoalesced`;
  `HvcGestureOutcome` KDoc.
- `DispatchHvcSetCurReturnContractTest.kt` — coalesced (survived=false) → no persist.

---

## §voice — User-Facing Register Law (Foundational)

The register of a user-visible line follows the ROLE of the text: navigation (headers, titles, tabs, folder/container names, chip labels) is plain; everything else the listener reads — explanatory prose, dialogs, teaching lines, and bare facts alike — is elevated, in the Engine's own nouns, with the fact in the first clause. Canonical text and the audit seat: `ui_canonical_registry.md` §V (registry.V1 role rule · V2 legibility guard · V3 noun rule · V4 seat + open rulings).

---

## §lifecycle — Session Lifecycle Law

**WL-SL-1 — I-NO-EXIT-BUT-A-TERMINAL**

A held request has no exit but a terminal. Every path that ends a launch owes the
coordinator FSM exactly one terminal (`SessionCreationDispatcher.publishTerminal`, a
per-launch CAS gate, never invoked under `installLock`); the pacing loop's own terminal
passes the same gate. A path that ends a launch silently turns a listener's tap into
silence with no message: under A5 the successor's `StartRequested` is held in STOPPING
until the predecessor's terminal, so a missing terminal is a permanent lockup with no
in-app recovery. `failLaunch` (ERROR, or CANCELLED when the guard is cancelled) and the
installer's three-arm section 5 are the only launch-ending publishers besides the loop.

**WL-SL-2 — I-SESSION-CREATED-ONLY-IN-STARTING**

`SessionCreated` is accepted by the coordinator only in STARTING (A6). A second session
is never built beside a running one; gapless is the drain-swap inside one session
(queue_charter TR6). Ratified as a decision, not an emergent property: a future change
that wants a second concurrent session amends this law first.

**WL-SL-3 — I-OWNERSHIP-IS-A-CLAIM**

Who cleans an adopted session is decided by one atomic claim
(`SessionLifecycleManager.startOwner`: START_PATH or NO_OWNER_CLEANUP), reset to
unowned only at adoption (`publishAdoptedSession`, the installer's section-3 publish),
never inferred from a proxy — not `trialJob` null-or-completed, not the launch guard,
not a flag reset elsewhere. `executeStartSession` claims START_PATH as its first act
and is refused (writing no field) if the no-owner cleanup won; `executeStopSession`
and `executeInvalidateSession` claim NO_OWNER_CLEANUP for a never-started adoption
and otherwise leave cleanup to the pacing loop's finally (`cleanupOwnerClaimed` is the
admission key of a STARTED adoption's own cleanup: the finally's, or the start-path
catch's when no loop was launched — exactly one of the two admits any one adoption). A start that throws after its claim
cleans its own adoption under that claim and emits its own ERROR completion event; the
claim is never released to a state nobody owns. The installer's section 5 reads the
claim once under `installLock` and decides its disposition from the owner, never from
the guard alone.

**Anchored at:**
- `Doctrine/architecture.md` §SessionCreationDispatcher — the three canon consequences.
- `app/src/main/java/com/voxmachinaaudio/player/engine/session/SessionLifecycleManager.kt`
  — `StartOwner`, `publishAdoptedSession`, `executeStartSession`, `executeStopSession`,
  `executeInvalidateSession`, `cleanupSessionState` KDoc caller census.
- `app/src/main/java/com/voxmachinaaudio/player/engine/session/SessionCreationDispatcher.kt`
  — `publishTerminal`, `failLaunch`, `installBuild` section 5 (`SectionFiveDisposition`).
- `SingleLifecycleSourceGrepTest` (pins (n)/(n2)/(o)/(p)/(s)/(t)) and
  `SessionLifecycleManagerStopCancelsCreationTest` (the two-thread stop and invalidate
  interleaves, the throw path, the owner transitions) under `app/src/test/`.
