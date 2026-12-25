---
name: Queue Layer Sub-Charter
description: Governing doctrine for track sequencing, pre-warm, transition, generation-tagged supersession, and skip handling
type: project
---
**Law tier:** Open to amendment

The engine plays one file. This charter governs playing many — with pre-warmed transitions, skip-storm robustness, and a foundation for gapless/crossfade without restructuring.

**How to apply:** All queue implementation must satisfy the laws enumerated here. Generation commit boundaries (G1) govern all async work. TransitionPolicy/TransitionState must never be conflated. PREWARMED_HARD_CUT is the only delivered policy of the queue foundation.

**Key laws** (an index of IDs; each law's text is its clause below):
- Queue foundation laws: L1, L2, L3, Q1-Q10, TP1, TP2, TP4, R1, R2, R3, G1, G2, G3, P1, P2, P4, P5, S1-S2, S3, D1, D2, D3, C1-C3, T11, T12, T13
- Fifth Amendment — Drain-Swap Doctrine: §TR6, §TR6(a), §TR6(b), §TR6(c), §TR6(d), §TR6(e), §PS1–PS7, §TR7, §TR8, §TR9
- Sixth Amendment — Synchronous Crossing Doctrine: §T14 (with its implementation scope and its STOPGAP), §T14(b), §T14(c), §T15, §T15(a)–(c), §CP1–CP4

---

## Queue foundation laws

**L1:** PlaybackQueueCoordinator above PlaybackCoordinator (which/when vs how). The one lawful exception is the commit window's pointer return (for every drain-swap commit, under every fidelity policy and on every payload): section 6(a) advances the queue pointer to B at the commit, while A's tail sounds until the audible boundary, so for every drain-swap commit that has a `fromTrack` (the commit-time audible-from flag, recorded under `queueLock` in the same hold that advances the pointer and takes the pending count, and cleared with the pending transition) the resolver `audibleTrack()` names its `fromTrack`; the bridge's `cancelSpeculation` returns the pointer there under `queueLock`, by A's queue entry id when known (failing closed if that entry has left the queue) and otherwise with one backward `advanceTo`, republishes the queue snapshot, and reports the return so a jump to the sounding track restarts it rather than meeting the same-index short-circuit; the rebuild restart (`RestartCurrentAtPositionMs`) resolves through it as seek does; and the four recovery bookmark readers take their queue index from `audibleQueueIndex()` (the raw queue index of `audibleTrack()`, mapped as the pointer return maps it).

Every queue snapshot published while a commit window is open names the sounding track as current (its index, display index, and the next and previous tracks relative to it), rebuilt at each publish at the one publish choke point and never latched; the boundary publishes a fresh snapshot, never the one captured at the commit.

Removing the committed track inside its window leaves the queue at once but never stops A: the removed track's successor in play order is read before the removal (none when it would be the removed track or A itself) and the pointer is placed on it, or on A when there is none; A finishes whole, and at the audible boundary the committed transition is withdrawn and the session cuts to that successor by the T14 door (or its cold-start fall-through), or, with no successor, the queue ends after A and nothing replays.

A commit with no `fromTrack`, and every command outside a commit window, is untouched; a Wide pick that cuts over calls `cancelSpeculation` at its tap as a skip does, so inside a window it too starts from the sounding track. The pick publishes nothing at its tap: as on a skip, the new queue and the pick are first published when its cut lands (or falls through cold), and while the last published snapshot predates the queue's replacement, a jump, removal or move addressed by a displayed index or entry id is dropped, never resolved against the new queue (derived per event, never latched). A Wide removal of the current track outside a commit window (G2) follows the same two rules: it calls `cancelSpeculation` and publishes nothing at its tap (except when the next track's prewarm is in flight at the tap, whose cancel publishes the new queue early, exactly as on a skip), and the guard covers its window (the removal advances the same load epoch), asked at the head of both remove entries ahead of that call; inside a commit window the removal is left to the G1-R route above, with no cancel.

A navigation (skip, previous, jump, stop, a queue start, or a restart of the current track) is applied in one `queueLock` hold. When the pending-transition ledger is non-empty in that hold (for a navigation that cancelled, a commit landed between its cancel and this hold; for a queue start, which cancels nothing, the old session's ledger outlived it), the hold first returns the pointer to the sounding track by the same resolution as the cancel (by A's queue entry id when known, failing closed; otherwise one backward `advanceTo`) and fences the ledger, then applies the event; a jump so returned restarts the sounding track instead of meeting the same-index short-circuit, and a skip fade stamped at a tap that a commit outran is not honoured (the cut is plain). With an empty ledger the navigation applies as it did.

**L2:** Queue coordinator is pure state machine, JVM-testable

**L3:** Pre-warm is pipeline-only — no transport, no USB resources

**Q1-Q9:** Queue data model, repeat/shuffle policy, Fisher-Yates permutation owned by queue

**Q10:** With a transition or skip crossfade length above zero, under WIDE with the USB pipeline owning the output, or under HERETICAL with the Heretical lane owning it, the queue arranges the upcoming part of a shuffle so that neighbouring tempos match. It is asked only by a press that turns shuffle on, and by a queue start made by hand that is shuffled or made while shuffle is on. The shuffle applies at once and the arrangement follows. At most the next 500 entries are arranged: each place takes the first of the ten earliest remaining whose head tempo matches the tail of the track before it, else the earliest remaining. The current entry and every entry id stand, and no entry is added or dropped. The arrangement has its own landing. The entry ids it was read against are its witness, checked in the hold that applies it, in place of G1's generation; it increments none. It is dropped whole when the condition no longer holds, those ids differ, the press it answers has been undone, or a cut made after it was asked is pending. While one track is handing over to the next, the next entry also keeps its place and the arrangement starts from it. No change of fidelity policy or crossfade length, no scan and no restart of the queue's own tracks reorders the queue; a restart at an entry further on in a shuffled order only brings that entry forward, so that none is passed over.

**TP1:** TransitionPolicy (PREWARMED_HARD_CUT, GAPLESS reserved, CROSSFADE declared 2026-11-04, reported on the transition event at the audible boundary of an armed, mixing Passage and in the snapshot as a read-only projection while its mix sounds; see TP2) vs TransitionState (Idle, Pending, Crossfading reserved, AbortingCrossfade) — orthogonal, never conflated

**TP2:** PREWARMED_HARD_CUT is the honest name — transport cycles, pre-warm eliminates decoder latency. `TransitionPolicy.CROSSFADE` is declared (2026-11-04) and reported on the one-shot transition event dispatched at the audible boundary of an armed, mixing Passage. The snapshot names CROSSFADE as a read-only projection (`snapshot()`) while the deployed position (`framesEmitted − pipelineDepth`) lies within the mix's audible span (from the cut's audible boundary to the mix's end, as the session reports it), recomputed on every pacing tick, so it is stale by at most one pacing tick while the session lives. The session's own disposal of the Passage (seek, T14, flush) withdraws the span, and a generation change or a session's end withdraws the projection at once. The coordinator's `_transitionPolicy` stays PREWARMED_HARD_CUT, unaltered; a forfeited, released or unarmed Passage reports PREWARMED_HARD_CUT. No event or snapshot reports a crossfade that does not sound. Under HERETICAL, which has no coordinator, the service's own snapshot names CROSSFADE while the play head lies within the mix's audible span, renewed at the mix's audible start and end; no transition event is dispatched.

**TP4:** Transport cycles on every transition. **Superseded by the same-regime commit paths** (the transition charter's T1 SOURCE_SWAP: the §TR6 drain-swap and the §T14 immediate cut) for transitions where `TransitionFeasibility == SAME_RENDER_REGIME`: source swap without transport cycle is now permitted. TP4 remains governing law for `REGIME_BREAK` transitions, where full transport cycle is irreducible. CROSSFADE, reported only for an armed, mixing Passage (TP2), alters neither clause.

**R1:** Continuous transition lawful only within same render regime

**R2:** TransitionFeasibility (SAME_RENDER_REGIME / REGIME_BREAK) computed during pre-warm

**R3:** Mode change increments generation

**G1:** **Governing law** — any operation making work visible/audible/authoritative must validate generation immediately before committing

**G2:** Coordinator increments, operations self-cancel at next commit boundary

**G3:** Generation is monotonic AtomicLong

**P1:** PrewarmContext sealed type (Idle/Building/Ready/Failed) with cleanup duties

**P2:** PrewarmContext carries generation

**P4:** PREWARM_THRESHOLD_FRAMES engineering-derived from worst-case pipeline construction

**P5:** TransitionFeasibility computed during pre-warm

**S1-S2:** Newest-intent semantics, skip increments generation unconditionally

**S3:** Mandatory rapid skip tests (2, 3, 5 skips + mid-prewarm + mid-crossfade)

**D1:** QueueSnapshot in PlaybackDiagnostics event-driven tier (includes transitionFeasibility)

**D2:** TrackTransitionEvent on dedicated SharedFlow — not embedded in snapshots

**D3:** Emission ordering guaranteed — event before snapshot

**C1-C3:** Crossfade foundation — `TransitionPolicy.CROSSFADE` is declared (2026-11-04) and reported on the transition event at the audible boundary of an armed, mixing Passage, and in the snapshot as a read-only projection while the mix's audible span (from the cut's audible boundary to the mix's end) sounds, withdrawn at once by a session's end (TP2). Under HERETICAL the service's own snapshot names it (TP2).

**T11 — HARD CUT COMMIT POINT**: For PREWARMED_HARD_CUT, source swap occurs at the first read boundary after `Prewarm.Ready` under the active generation. No drain-to-zero requirement. Enforced via `SwappablePcmSource.swapSource()` — proactive, not reactive. Parity with crossfade timing discipline. Generation check in adapter satisfies "under the active generation" (Law G1).

**T12 — RENDER DOMAIN CONVERGENCE**: All sources presented to `CrossfadeSource` must already conform to the session's held regime (sample rate, channel count, bit depth). `CrossfadeSource` performs no transformation. Any violation is a fatal admission error at session assembly, before `CrossfadeSource` is constructed. Blame falls at the seam that failed (Charter §I.1 — Build for truth, not convenience).

**T13 — SILENCE IS DATA**: During transition gaps, the session must continue delivering valid PCM frames representing silence within the held regime. Under no condition shall the transport underrun. Silence is produced by `GeneratedSilenceSource` (existing `PcmFloatSource` returning zero-filled frames indefinitely in the held regime). Silence is not absence — it is intentional output that preserves clock stability and DAC lock.

---

## Fifth Amendment — Drain-Swap Doctrine

**§TR6 — SOURCE_SWAP is Deferred-Commit, Single-Phase on Causal State.** When SAME_RENDER_REGIME is feasible and the coordinator issues SwapSource, the engine prepares the next source in a pending slot but does NOT close the current source. The current source drains to exhaustion. At exhaustion, the swap commits — and the commit is **single-phase atomic on the pacing thread** for the causal-state set listed in §TR6(a). Audible-boundary-deferred display state is enumerated in §TR6(b) and is the sole surface that remains two-phase. This supersedes T11's "proactive, not reactive" swap timing for the gapless path. T11 remains valid for the immediate `swapSource()` API which is retained but unused in the gapless production path.

**§TR6(a) — Single-Phase Causal Commit (pacing-thread, inside `commitCallback`).** The following state transitions MUST occur as an indivisible sequence on the pacing thread, within the `onSwapCommitted` callback body registered at `prepareSwap()` time, in the stated order — except that, with a float resampler in the path, item 5's staging and §TR6(b)'s registration are PLACED at the exact audible output index (§TR6(b), "The audible boundary with a resampler in the path"), not inside the callback body:

1. **§TR6(a) step 1 — Generation re-verify, two layers and a hold check.**

   **(i) Preventive — at swappable commit gate.** Inside `tryCommitPending()` of `SwappablePcmSource` / `SwappableByteSource` / `SwappableDsdByteSource`, before `current.getAndSet(pendingSource)`: if `expectedGeneration` (captured at `prepareSwap` dispatch) differs from `generationFn.invoke()` (reads `queueCoordinator.currentGeneration.get()`), the pending source is closed, all pending-slot fields are cleared, and `onStaleGenDiscard` is invoked outside the lock (wakes pacing via `signalDrainSwapPending` when the bridge was in drain-phase at dispatch). `tryCommitPending` returns `false`. The physical swap does not occur — no split-brain.

   **(ii) Reactive — inside `commitCallback`.** After the preventive guard passes, `tryCommitPending` exits the `synchronized(pendingLock)` block and invokes `cb?.invoke(durationFrames)` OUTSIDE the lock (§PS3 Capture-Clear-Invoke). In that narrow window a skip or T14 can still bump `queueCoordinator.currentGeneration`. The reactive guard at the top of `commitCallback` re-reads the generation; on mismatch it dispatches `StopSession` + `PublishSnapshot` via the post-lock trampoline (`pendingPostCallbackCommands`). Steps 2–7 are skipped. The session tears down; the newer generation's in-flight T14 or SwapSource starts the correct track on a fresh session. This is the only path where the physical swap has already landed — the reactive guard is the slow-stale recovery.

   **Why both.** The preventive guard eliminates the split-brain for the common case (generation already stale when the source exhausts); the reactive guard is the structural recovery for the residual window that §PS3's lock-release-before-invoke permits. One is not a bandaid for the other; both are doctrinally required. The hold check (iv) sees a bump that lands after the reactive guard. For the same staleness the reactive guard (ii) also stops the session, while the hold check (iv) takes no act; (ii)'s stop is not a requirement. Cross-reference: §T15(c) re-verify pattern is satisfied at the preventive layer (gen-check immediately before the state-write block when no suspension point intervenes); the reactive layer is the post-suspension variant (suspension is §PS3's lock release + callback dispatch).

   **(iii) Swap exclusion — queue edits against the physical swap.** A queue edit that changes the true next track (`QueueManager.trueNextEntryId()`, the one predicate, consistent with `peekTrack(1)`) and bumps neither the generation nor any epoch (S1–S2 and the media-session position gate are untouched) must not race the physical swap.

   - **The linearization point.** The swap decision in `tryCommitPending` (inside `pendingLock`, which raises a commit-in-flight flag until the commit callback returns) is the linearization point. The bridge runs such an edit inside the active swappable's `withCommitExcluded` block, under `queueLock` (order `queueLock` → `pendingLock`; the pacing thread never takes `queueLock` while holding `pendingLock`; the callback still runs outside `pendingLock`, §PS3).
   - **Before or after the swap.** An edit lands either wholly BEFORE the swap, cancelling the staged swap in the same hold (the drain-phase extension reversed once, the drain-swap signal and the prewarm latch and context cleared, the staged DSD pipeline and the prewarm job cleaned up afterwards, outside the locks, against references captured in the hold), so the outgoing track plays out whole and the true next track starts at the boundary; or wholly AFTER the commit's queue hold, where it is a window edit, resolved relative to the committed track.
   - **While a commit is in flight.** While a commit is in flight the edit is not applied: it waits, bounded (1 s, then it applies unexcluded and logs), and is retried. The 1 s bound is RULED RESIDUE; its known cost: past 1 s the edit applies unexcluded, which can pass over an inserted track or, when the staged track is removed, take the void path and stop.
   - **The staged target.** Staging re-verifies the target: `SwapSource.toEntryId` must equal `trueNextEntryId()` in the same `queueLock` hold as `prepareSwap` and the drain-phase extension; a stale target is not staged and the prewarm re-fires. A DSD arm claims the staged-pipeline slot inside that same hold, after the checks, and stops the pipeline it supersedes only after the hold, so a stale arm never stops the pipeline staged for the true next track.
   - **The predicate.** The predicate is the queue entry, not the file: an edit that only exchanges two entries of one file counts as a change and withdraws. A prewarm result whose target is no longer the true next track is dropped by the coordinator. A staged swap with no `toEntryId` is not target-checked.

   **(iv) Hold check.** Inside the commit's `queueLock` hold, before any queue act, the commit re-reads the cancellation epoch and then the generation, both captured at the swap's dispatch (the `SwapSource` dispatch). A commit failing either takes no queue act: no pointer advance, no ledger count, no audible-from flag, no void, no `StopSession`. The superseding command owns the pointer and the session, and the landed physical swap is not undone. This is the §T15(c) re-verify at the state write.
2. **Queue identity advance.** `queueCoordinator.commitDrainSwap(fromTrack, toTrack, generation)` — authoritative queue pointer move. Commands returned by `commitDrainSwap` dispatch via a **post-lock trampoline** (executed after the swappable's `pendingLock` is released, same pacing thread, before the next pacing-loop iteration) to avoid re-entrancy under `pendingLock`.
3. **Sealed Witness integrity bump.** `val newGen = native.bumpIntegrityGeneration()` → `assembler.resetIntegrityCrcsToGeneration(newGen)`. See §TR6(c) for native semantics.
4. **Active source identity.** `setActiveTrackUriString(pending.request.uriString)`.
5. **ReplayGain re-seed — tags cached, the normalization factor STAGED.** `onDrainSwapSourceAdvanced(pending.sourceMetadata)` runs inside the `GainController` staging bracket (`stageNormalizationAround`), wrapped in `try { } catch (t: Throwable) { Log.w(...) }` trampoline. The incoming track's tags are cached and its DIGITAL normalization factor is **staged on the native boundary marker** (`nativeStageNormalizationAtBoundary`, same written-byte cursor as `setBoundaryMarker`); **nothing reaches the wire here** — the live gain stays the outgoing track's until §TR6(b) item 6. **With a float resampler in the path the bracket, the push and the marker are placed at the exact audible output index (`HotSwappableResamplerSource.atOutgoingEnd`, §TR6(b)), not inside the callback body: the kernel's look-ahead lies between the commit and the incoming track's first frame, and a stage taken at the commit would sit on the outgoing track's last output.** HARDWARE-RG likewise fires at §TR6(b), never here. RG re-seed must not tear down the commit if the tag lookup or scalar computation throws; audio continuity is the governing law (charter.§I.1).
6. **Prewarm fields.** `prewarmSourceMetadata`, `prewarmTargetFrames`, `prewarmFileDurationMs`.
7. **Session description.** `setSessionDescription(...)`.

Because the commit advances the pointer, the prewarm's next track is `peekTrack(1)` from the pointer; no in-flight count offsets it.

**§TR6(b) — Audible-Boundary Phase B (display identity, deferred).** The following state is registered as a `PendingTransition`, pushed onto `pendingTransitions`, and applied only when the boundary marker is wire-deployed (native reservoir consumes the marked byte and issues the boundary event). It is registered at §TR6(a) time when no float resampler is in the path, and at the audible boundary defined next when one is:

**The audible boundary with a resampler in the path.** The audible boundary is the incoming track's first output frame. A float resampler holds a look-ahead (its group delay plus block latency), so at the commit the outgoing track's last output is still to come, that far behind the decode cursor: neither the commit position nor the written cursor at the commit is the boundary. The boundary is an exact OUTPUT INDEX, computed at the commit inside the committing read: the output the outgoing kernel still owes — `ceil(inputConsumed · R / r)` less what it has delivered, exact by the cascade's totals law (after flush, n input frames yield exactly ceil(n · P / Q) output frames) — counted from the start of that read. The `PendingTransition` push, `setBoundaryMarker` and the normalization staging are placed together at that index: every read is truncated at it, and the placement runs when the stream has been returned up to it, so `newTrackOffsetFrames`, the marker and the staged factor all take the cursor of the incoming track's first byte, byte-exact, and none leads the audible edge. Only the pending-transition ledger count (`pendingTransitionCount`) is raised at the commit, so `seekTo`, the prewarm stay-latch reset guard and the gain controller's pending window read "a transition is pending" from the commit on. A cancellation between the commit and the boundary (the epoch bump) voids the placement: nothing staged, nothing pushed, no marker. A bypassed outgoing track owes no output, and the placement is the start of the committing read; a same-rate commit that keeps the kernel places at the output the kept kernel still owes.

1. **Source metadata publish.** `diagnosticsPublisher.updateSourceMetadata(pending.sourceMetadata)` — fires before the `displayCommands` dispatch loop so `staticDiag.source` (bit depth / sample rate / codec) is coherent with the `PublishSnapshot` emitted inside that loop. Null-guarded: no-op if `pending.sourceMetadata == null`.
2. `queueSessionGeneration.set(pending.generation)` + `(activeSession as? PacedStreamingSession)?.monotonicAdvanceTrackGeneration(pending.generation)` — display-side generation token. **Must stay together** — `MediaSyncProjection`'s position-coherence gate (`diag.trackGeneration == queueGen`) depends on both advancing at the same audible instant to correctly suppress position updates during the A→B window. (Per §TR9, the T14 Success path uses `updateAndGet { maxOf }` for `queueSessionGeneration` and `monotonicAdvanceTrackGeneration` for the session field; drain-swap Phase B at this site uses plain `.set` for `queueSessionGeneration` because the pacing thread is the sole writer here, and the helper for the session field whose getter is now read-only.)
3. `setTrackOffsetFrames(newTrackOffsetFrames)` + `setCurrentTrackDurationFrames(newDurationFrames)` — seek-bar base/range at audible track start. **Must stay together with (2)** — otherwise `trackDeployedFrames = framesEmitted − trackOffsetFrames` goes negative during the gap while the gen-gate passes, publishing anomalous MediaSession position. `newTrackOffsetFrames` is `framesEmitted` at the audible boundary defined above — the incoming track's first output frame — with a resampler in the path as without one.
4. `onTrackSessionEnded` → `setScrobbleEndedViaTransition(true)` → `setActiveScrobbleMetadata(incoming)` → `onTrackSessionStarted(incoming, Instant.now())` — Last.fm doctrine: scrobble transition at audibly-starting boundary.
5. `PublishSnapshot` + `TrackTransitionEvent` emission on the dedicated SharedFlow (§D2, §D3) — UI flourishes (art transition, BP badge) fire at the audible instant.
6. **Normalization factor promotion.** The DIGITAL normalization factor staged at §TR6(a) item 5 is promoted to the wire **natively, byte-exact, at the boundary byte** — the first byte of the incoming track's first output frame, as the audible-boundary paragraph above defines it, with a resampler in the path as without one — the transport worker reads a drain-side pending entry at assembly and splits the chunk at the threshold (`ApplyGainAcrossPendingNorm`); the Kotlin §TR6(b) handler then publishes the captured display value (`PendingTransition.displayedNormalization` → `GainController.onBoundaryReached`) so the Pipeline Card and the Legible Gain rows follow the audible boundary. The HARDWARE resync (`onHardwareRgBoundary`) fires here, and also at a Passage's crossfade edge and at a seek's disposal of a pending edge. A pending factor is promoted the instant the bytes it waits behind cease to exist (seek, skip, clear, flush, T14).

   - **The threshold move.** Promotion stays byte-exact. The pacing thread may move the newest pending entry's threshold to or beyond the written cursor, by an offset in whole frames from the cursor, and only while that entry sits at the cursor or is unplaced.
   - **The skip fade, under the hold flag.** Under the skip-fade hold flag (DIGITAL with DVC on, and a skip-fade request), the withdrawal stages one unplaced entry (threshold `LLONG_MAX`) carrying the pair in force at the cut, instead of the cut entry, and returns that pair to the caller. The seed writes the unplaced entry from inside the cut through UPDATE_PENDING, and it is moved at the mix's first byte, or first by a stage behind it.
   - **The skip fade, without the hold flag.** The withdrawal stages one gain entry at the cut, carrying the factor in force there. The T14 seed overwrites it through UPDATE_PENDING. It has no marker, and it is promoted at assembly like any other entry.
   - **The copy clamp.** The withdrawal's copy is clamped at the earliest popped entry that has been moved, evaluated before any change; the `moved` bit is set only by the threshold move and by a stage behind an entry ahead of the cursor. The clamp applies with the flag and without it; with no moved entry popped, the copy is not clamped.

This phase remains deferred because display-surface state is user-observable as "where am I in this track" and "what track am I on"; earlier application would reveal the commit boundary by up-to-reservoir-depth duration before the user hears it.

**§TR6(c) — Sealed Witness Integrity at the Drain-Swap Boundary.** The native primitive `BumpIntegrityGenerationOnly` (in `usb_iso_transport.cpp`):

1. Takes `g_reservoir.mutex`, so the bump lands wholly before or wholly after any append, read or flush.
2. Sets `g_integrity_arm_watermark = g_cumulative_written_bytes` — in the same real drain units as `g_cumulative_drained_bytes`. Bytes still in the reservoir lie below it and belong to the previous generation; bytes written after this store lie at or above it and belong to the new generation.
3. Moves no cursor. There is one drain cursor, `g_cumulative_drained_bytes`, advanced only inside `ReadFromReservoir`'s hold; the worker classifies each chunk against the value captured there. A bump landing anywhere relative to a worker iteration therefore cannot shift the coordinates of any later chunk.
4. Resets the running per-generation CRCs and counters via `ZeroRunningIntegrityCrcs()`. The seqlocked checkpoint snapshot is not touched.
5. `g_integrity_live_generation.fetch_add(1, release)` — release ordering pairs with the worker's acquire-load at the top of each iteration; the worker stamps the snapshot generation itself when it observes the change.
6. Returns the new generation value atomically via the JNI call (eliminates the bump-then-separate-read race).

The native worker hash loop implements **byte-granular straddle split** at the gen watermark: a URB chunk spanning cumulative positions `[chunk_start, chunk_end)` is decomposed by `hash_offset = max(0, wm - chunk_start)`, `hash_bytes = actual_read - hash_offset`. Only `[hash_offset, actual_read)` of the chunk feeds the new generation's CRCs. The split is applied **symmetrically to BOTH `source_crc` (pre-gain) and `transport_crc` (post-gain)** with identical `hash_offset` and `hash_bytes` — the byte boundary is identical across the two accumulators. The split composes with the existing checkpoint-interval split: rebase buffer pointer by `hash_offset`, range by `hash_bytes`; `content_before` math is unchanged (already the per-track cursor). `chunk_start` is the true drain position captured inside the read's hold (`norm_drained_before`) and `chunk_end = chunk_start + actual_read`; `g_integrity_bytes_hashed += hash_bytes` (eligible bytes only).

The Kotlin assembler's ledger is reslaved via `resetIntegrityCrcsToGeneration(newNativeGen)` at the §TR6(a) callback — no ledger clear; old-gen entries remain valid for old-gen lookups, new-gen entries accumulate forward from 0 bytes.

**Enforcement loci.** §TR6(a) single-phase commit enforced in `QueueEventBridge.commitCallback`. §TR6(b) Phase B push occurs at the audible boundary — at the end of the callback when no float resampler is in the path, otherwise in `placeBoundary`, run by `HotSwappableResamplerSource.atOutgoingEnd` at the exact output index — via `pendingTransitions.addLast(...)` + `setBoundaryMarker(epoch)`; Phase B apply at `applyBoundaryTransition` triggered by native boundary event. §TR6(c) native in `usb_iso_transport.cpp` (hash loop + `BumpIntegrityGenerationOnly`).

**Cross-references.** §TR6(a) discharges under §T15(a) (pacing-thread-owned handshake) and §PS4 (Pacing Thread Sanctity — non-blocking duties only). §TR6(a)'s re-verify guard satisfies §T15(c) post-suspension invariant (re-verify variant). §TR6(c) is the drain-swap cut body declared abstractly in §T15(b).

**§TR6(d) — Resampler Reconfiguration at Drain-Swap.** When a natural drain-swap advances to a source with a different native sample rate (float sessions only; integer-bypass cross-rate transitions are excluded by the `canPrewarmIntegerBypass` admission gate), the active session's `HotSwappableResamplerSource` MUST be reconfigured to the new rate.

(i) On the pacing thread, inside `onSwapCommitted`, `swapSource(newSource)` completes first (inside `prepareSwap`'s commit path), then `sessionResampler?.reconfigure(newSourceRateHz)` executes synchronously — both sequentially ordered on the pacing thread before the first `readInterleaved()` call on the new source. `reconfigure()` is pacing-thread-only and may not be trampolined.

**It runs inside the outgoing kernel's own `readInterleaved` (the commit fires inside the seam's read, which the outgoing kernel is serving), and the call therefore carries the retiring-kernel contract:**
- **(a) Retire, do not discard — the outgoing kernel is drained, its Kotlin overflow and then its native flush until it answers 0 (its look-ahead, group delay plus block latency), into the wrapper's tail queue and then closed; the tail is served, whole and in order, after the callback returns and before the successor's first output, so the outgoing track plays out to its last sample.**
- **(b) Strand, do not drop — the frames the outgoing kernel's in-flight upstream read returns are the incoming track's, at the incoming rate: they are kept and handed to the successor as its first input (or, when the successor needs no kernel, queued behind the tail); none is processed at the wrong rate and none is dropped.**
- **(c) Bypass → kernel — when the outgoing track ran in bypass and the incoming track needs a kernel, the committing read's raw frames are handed to the new kernel the same way and none is returned as audio.**
- **(d) The boundary is placed at the exact output index (§TR6(b)).**
- **(e) The successor starts empty — its history belongs to a different track — and its leading delay is trimmed.**

**The staged successor.** The successor is built ahead, off the pacing thread, when the incoming track is prepared (`stageForRate`), staged and keyed by (source rate, target rate, mode); the commit installs it finished, and only when the key still matches — a stale or unfinished stage is discarded and the kernel is built in place (the declared fallback: a missed stage costs the build, never a frame).

**The mode.** The mode is fit-first: the preference when it fits the memory ceiling, else MATHEMATICAL when that fits (the divergence published), else the build refuses typed. A conversion beyond the resampler's memory ceiling under every mode is refused at admission, before runtime, with the existing skip code E23; a build that fails when it reaches here is typed (`ResamplerBuildRefusedException`) and leaves the outgoing kernel, rate and mode as they were.

(ii) On the engine thread (via trampoline from `onSwapCommitted`): `recomputeLiveFidelity()` rebuilds `dspChain` membership; and `ResamplerConfiguration` diagnostics are updated — **assembled from the built kernel's native `describe`: the ordered stage list (kind, p/q, input and output rate, taps, block, per-phase taps, cut, beta, delay), the total group delay and block latency in source frames, the exact ratio P/Q, the build-peak bytes, the FIR span, and the RUNNING filter mode; the scalar summary fields of the retired kernel (tap count, phase count, taps per phase, passband factor, Kaiser beta, window type) are gone — the tap count survives only as the sum of the stages' taps — and no literal of the retired kernel remains; with no description (a host without the native library) the configuration carries the true rates and mode and says it is undescribed (`described = false`), never a fabricated figure**.

**Post-resampler processors.** Post-resampler processors (EQ, Crossfeed, AuditoryComp, Convolver) are NOT touched — they are calibrated to the session's spec rate (`ctx.spec.sampleRateHz`), which is invariant within a same-regime cohort (see §TR6(e)).

Enforced in `QueueEventBridge.onSwapCommitted` (pacing) and `SessionCreationDispatcher.onResamplerReconfigured` (engine trampoline).

**§TR6(e) — Truthful Cadence.** Post-resampler DSP processors (EQ, Crossfeed, AuditoryComp, Convolver) are constructed against `ctx.spec.sampleRateHz`. Source-domain rates do not reach post-resampler processor constructors. Drain-swaps within a same-regime cohort do not touch post-resampler processors (post-resampler rate is invariant). `activeDspProcessingRateHz` carries the spec-domain rate, invariant within a session, set at session-build.

**§PS1–PS7 — Pending-slot and position laws:** Govern the deferred drain-swap via the SwappablePcmSource pending slot: pending-slot accounting, commit sequencing, the AtomicLong targetFrames extension on commit, callback authority, duration sourcing, and position duality.

**§PS1 — Single Pending Slot.** SwappablePcmSource holds at most one pending source. A second `prepareSwap()` closes and replaces the first. No queuing, no chaining.

**§PS2 — Extend on Commit, Never on Prepare.** `targetFrames` is modified only when the swap auto-commits (source exhaustion). Prepare is free; cancel is free. No frame accounting debt, no ledger to unwind.

**§PS3 — Capture, Clear, Invoke.** At commit time: capture all three shared values (`pendingDurationFrames`, `onSwapCommitted`, `pending` source) to locals. Clear/null/zero all shared pending state. Close old current source, install captured source as current. THEN invoke captured callback with captured duration. All shared state is clean before the callback executes. Prevents re-entrancy, stale reads, and double-fire.

**§PS4 — Pacing Thread Sanctity.** The `onSwapCommitted` callback executes on the pacing thread. Its duties are strictly non-blocking: update `@Volatile` engine fields, publish to StateFlow, set `trackOffsetFrames`. No coroutine launch, no blocking I/O, no re-entry into complex engine logic.

**§PS5 — Decoder Truth for Duration.** `trackBDurationFrames` is sourced from the decoder: `FlacPcmSource.totalSamples` or `FfmpegStreamInfo.totalFrames`. Never from MediaStore estimates or MediaExtractor probes. Settled at pipeline open time, consistent with Law T4.

**§PS6 — Position Duality.** The engine publishes two position semantics:
- `framesEmitted`: session-continuous, monotonically increasing across track boundaries. Used by pacing and transport diagnostics.
- `trackRelativePosition = framesEmitted - trackOffsetFrames`: current-track-relative. Used by seek bar, position labels, and user-facing diagnostics.
`trackOffsetFrames` is set to `framesEmitted` at swap commit time. Initially 0.

**§PS7 — Engine Owns Track Duration Truth.** The engine publishes `@Volatile currentTrackDurationFrames: Long` — set at session creation (Track A), updated on swap commit (Track B). The ViewModel reads this as engine truth for seek bar range and position display. No UI-side inference from transitional bookkeeping.

---

**§TR7 — T14 SINGLE-FLIGHT BUILD TRACKER.** The `activeBuildJob` field tracks the single in-flight Phase A coroutine for the ImmediateCutSwap path. Each new `executeQueueImmediateCutSwap` call must: (i) arm T14 ownership for the new generation via `armT14(capturedGeneration)` BEFORE cancelling `activeBuildJob`; (ii) cancel the prior `activeBuildJob` with a `CancellationException` carrying the superseding generation; (iii) launch a new coroutine on `Dispatchers.IO` for the new generation's Phase A build. Arm-before-cancel ordering is load-bearing: the cancelled prior-generation coroutine's `invokeOnCompletion` handler calls `disarmT14(priorGeneration)`, which is a no-op if the new generation has already armed ownership. Reversing the order creates a window where disarm fires against a generation that has not yet armed, incorrectly clearing T14 in-flight state.

A newer Phase B continuation (`withContext(NonCancellable)`) for a later generation is permitted to run concurrently with an older Phase B continuation that was not cancelled before it entered `NonCancellable`. Each Phase B owns its own payload release via its internal `ownershipTransferred` finally gate. The monotonic-write invariant at §TR9 closes the generation-tracker race that concurrent Phase B completions create.

`activeBuildJob` is `@Volatile` — written on Main (synchronous phase of `executeQueueImmediateCutSwap`), read implicitly on IO (Job state). Cancelled and nulled at `cleanupQueue()`.

---

**§TR8 — PHASE B NON-CANCELLABLE COMMIT.** After Phase A (`buildPipelineForImmediateCut`) returns normally, Phase B (`commitPipelinePayload`) executes inside `withContext(NonCancellable)`. Phase B runs to a terminal branch regardless of any cancellation signal — from a newer `activeBuildJob` cancel or from scope teardown. This is intentional: Phase B holds a built `SessionPayload` whose release must occur on exactly one terminal path; a `CancellationException` firing mid-Phase-B would leave the payload unreleased unless the outer coroutine body had its own finally, which the bridge coroutine does not (no outer payload tracker). Phase B owns release via its internal `ownershipTransferred` finally gate on all terminal paths (T14 Success, T14 Wedged, T14 Superseded, regime-mismatch cold-start, FAIL_COLD_START, DISCARD_STALE).

Duration of Phase B is bounded: the `withTimeoutOrNull(500)` on the pacing-thread ack provides the primary bound; obligation execution or cold-start dispatch adds sub-50ms typical overhead. Worst-case exposure is ~500ms + cold-start dispatch.

The window between Phase A returning and Phase B entering has no suspension point — a pending `CancellationException` does not fire there. A Phase B that begins is guaranteed to reach a terminal branch.

---

**§TR9 — T14 SESSION GENERATION TRACKERS (MONOTONIC).** On `T14Result.Success`, `queueSessionGeneration` AND `currentTrackGeneration` MUST both be updated unconditionally before the post-ack generation re-check, using `AtomicLong.updateAndGet { existing -> maxOf(existing, capturedGeneration) }`. Both writes must be adjacent in the Success branch, reflecting hardware reality — the pacing thread is already streaming `capturedGeneration`'s content at the time the ack is observed.

Monotonic update at the T14 path is mandatory because §TR7 permits an older Phase B continuation (`Dispatchers.IO`) to complete concurrently with a newer one. Without monotonic semantics, a stale continuation could regress either tracker backward, fracturing the §TR6(b) pairing law (`queueSessionGeneration` and `currentTrackGeneration` must advance together at the same audible instant) and suppressing terminal events at the SLM generation gate (`getQueueSessionGeneration() == currentGen`).

For `currentTrackGeneration`, the `monotonicAdvanceTrackGeneration` helper (a wrapper around `updateAndGet { maxOf }`) is used **uniformly across all write sites** for defense-in-depth and surface uniformity. At single-writer sites (drain-swap pacing-thread commit, adoption seeding under job-cancel in `SessionCreationDispatcher`) the uniform monotonic call is provably equivalent to plain `.set()` under the single-writer invariant; the helper form is the established convention. For `queueSessionGeneration`, the actual code uses plain `.set()` at the drain-swap and `executeQueueStartTrack` sites, plain `.set(-1L)` at cleanup (terminal reset — intentionally non-monotonic by design; known-benign because no reader races cleanup), and `updateAndGet { maxOf }` at the T14 Success site. Either primitive is correct at the non-T14 sites; what is mandatory is monotonicity at the T14 Success site where TR7 permits concurrent Phase B continuations.

The §TR6(b) pairing law (both trackers must advance at the same audible instant) is satisfied by the adjacency and unconditionality of the two writes within the same Success block. The pairing requirement is write-coupling, not write-semantic symmetry across non-T14 sites — drain-swap applies a single `.set()` to both trackers inside `applyBoundaryTransition` (pacing thread), which also satisfies single-writer ordering.

---

## Sixth Amendment — Synchronous Crossing Doctrine

**§T14 — TRANSPORT-CONTINUOUS IMMEDIATE CUT.** For user-initiated same-regime skips under SAME_RENDER_REGIME, the engine performs a pacing-thread-owned cut: flush reservoir, swap source, reset integrity ledger (Sealed Witness gen-sync), reset frame/clock/counter state, drain stale seek target, then ack. No listener-perceptible silence beyond the reservoir refill window (≤1s); no frame skip; new track audio begins at the first sample of the new track on the pacing thread's next emission after ack. Transport-continuous = no SessionState transition; session stays STREAMING. Primary users: manual next/prev tap when prewarmed pipeline is ready in the same render regime.

A user queue start (a pick from the library, a playlist, Shuffle all, or any other caller of `QueueEventBridge.startQueuePlayback`) is a T14 emitter when the bridge's single cut-over decision (`cutsOverOnTap`) holds: a non-empty list, a live `PacedStreamingSession`, the WIDE policy, no structural latch, and no pause requested. The queue is then replaced exactly as a cold start replaces it (`loadTracks`, one generation bump), its snapshot is deferred to the cut, as a skip's is (Now Playing changes when the cut lands, unless another queue publish lands in the window first, such as an add to queue or a shuffle toggle, which shows the new queue early; rail edits addressed to the old queue are dropped until the new queue is published — L1), and `handlePlayQueue` emits `ImmediateCutSwap` from the track sounding before the replacement instead of `StopSession` + `StartTrack`; the tap takes the skip's decision (`skipFadeAtTap`, `cancelSpeculation`, `stampSkipFade`, §SC16) and withdraws the old queue's staged swap, except while a commit is in flight, when the epoch fence and the cut own it. Every start the decision refuses, every policy but WIDE among them, is a cold start.

The removal of the current track is also a T14 emitter, outside a commit window (`pendingTransitionCount == 0` and no commit-time audible-from flag, read in the same `queueLock` hold as the resolution of the removed entry), under the same decision, on a queue that keeps at least one track: the bridge (`removeFromQueue`, `removeFromQueueByEntryId`) takes the skip's decision with the target the removal makes current (the raw next, or the previous when the last was removed), withdraws the staged swap as the pick does, and `handleRemoveTrack` emits `ImmediateCutSwap` from the removed track to that target instead of `StopSession` + `StartTrack`, publishing nothing until the cut lands, except when the next track's prewarm is in flight at the tap, whose cancel publishes the new queue early, exactly as on a skip (the removal bumps the same load epoch as a pick, so the stale-rail guard covers its window — L1). Removing the only track stops the queue, with no cancel and no stamp. Inside a commit window the removal is the G1-R route, untouched.

**§T14 (implementation scope).** T14 gates are codified at both Phase 1 emission and Phase 2 drain-wait. The cut primitive is observable from any live pacing-thread state in which the session is alive: STREAMING Phase 1, STREAMING Phase 2 drain-wait, and PAUSED-after-resume from either phase (latency bounded by ~100ms after `pauseRequested` clears). T14's scope is "same-regime immediate cut from any live session state". Cold-start fall-through is reserved for genuine eligibility failures (regime mismatch, structural-stale, transport wedged) AND for the residual "tap-while-paused-and-never-resume" case where the user does not lift the pause within the bridge's 500ms ack window — the inner pause sub-loops of `PacedStreamingSession` (Phase 1 and Phase 2) do not check `_t14Request`.

**§T14 — STOPGAP.** The statement above, that cold-start fall-through is reserved for genuine eligibility failures, carries one declared exception: a DSD Modulated session's manual skip takes the cold-start door (`issueImmediateCutColdStart`) in `QueueEventBridge.executeQueueImmediateCutSwap` before any T14 arming, because of Defect B (a manual skip under DSD Modulated can latch the TC44Grip silent, cause undiagnosed). The exception covers all four `ImmediateCutSwap` emitters: skip next, skip previous, the queue-index jump on the listener's tap, and the one emitter that no manual skip raises: the boundary jump of the G1-R route, which, at the audible boundary of a transition whose committed track the listener removed inside its commit window, cuts to the removed track's successor (`PlaybackQueueCoordinator.handleWithdrawnCommitBoundary`). The last two both reach the cut through `PlaybackQueueCoordinator.handleJumpTo`, and the fourth takes the same cold-start door under Modulated. A fifth and a sixth emitter, the Wide pick and the Wide current-track removal (`handlePlayQueue`, `handleRemoveTrack`), never reach this guard: each emits only under the WIDE policy, and a Modulated session is not Wide; removing the stopgap must still re-prove all six. Natural Modulated advances still drain-swap. The Modulated T14 arm is kept intact and dormant behind the guard. Delete the guard when Defect B has a diagnosis and a cure, and this paragraph with it.

**§T14(b) — Resampler Reconfiguration.**
`swapSource()` (T11) and `reconfigure(newSourceRateHz, keepOutgoingTail = false)` on the session's
`HotSwappableResamplerSource` MUST execute as a single atomic unit on the pacing
thread, inside the T14 gate's `is SwappablePcmSource` branch (which drains
`_t14Request`). Sequencing them as separate operations is forbidden.
**A user cut DISCARDS.** §T14 begins the new track's audio at its own first sample, and a cut has no join:
`reconfigure` with `keepOutgoingTail = false` discards the outgoing kernel's look-ahead, the queued tail and
every pending boundary action, and — when the rate is unchanged and the kernel is kept — resets that kernel
(history, overflow, counters) exactly as a seek does, so no frame of the outgoing track emerges at the new
track's head. (The gapless drain-swap, §TR6(d), keeps the tail; a filter-mode toggle keeps only the overflow
it had already produced, arch.DSP.1(a).)
**The build bound.** A user skip has no prewarm window of its own: the kernel a cut installs is a finished kernel
already staged for that rate when one exists (the next track's, staged at its prepare, §TR6(d)), else it is built
inside the unit. The build is bounded by the resampler's memory ceiling — the sole refusal ground, applied at admission
(fit-first, MATHEMATICAL tried before refusing) and never at the cut — and, for the linear-phase modes, measured:
`create` ≤ 5.6 ms on the SD855, `describe` ≈ 1 µs, inside one pacing chunk (≈ 10 ms). A cut therefore plays no filler
and waits for no build. The minimum-phase modes' create figure is unmeasured.
After the pacing-thread commit, the engine thread MUST call `recomputeLiveFidelity()` and
push updated `ResamplerConfiguration` (or null) — assembled from the built kernel's `describe` (§TR6(d)(ii)) — to
`EngineDiagnosticsPublisher`. These two
engine-thread duties are mandatory. No T14 write of `activeDspProcessingRateHz` is performed: the field is the
session-invariant spec rate, set at session-build (see §TR6(e)).
Byte/DSD domain T14 paths are unaffected (`resamplerRef = null` default; `reconfigure` not called).

**§T14(c) — The skip fade.**

- **Reach.** Under the session's own classified Wide policy, on the float payload domain and the RESERVOIR transport, with a skip length S > 0, step 1 of the cut withdraws the outgoing track's unplayed ring bytes beyond a guard instead of flushing them. Over at most S, the withdrawn frames are mixed with the incoming track's opening by the one site of charter.C1(a). The new track still begins at its first sample and no frame is skipped; the join is the declared mix. S = 0, an inadmissible pair, or any withdrawal failure takes the cut's plain reservoir flush (§T14). No other policy reaches it.
- **The wait.** While the incoming track is late, the withdrawn frames may play on alone. When both tempos are known and within the limit of charter.C1(a), the cut may also hold the incoming track back after the ack for less than one beat of the outgoing track, within the withdrawn frames, so that the beats coincide; the two tracks' measured beats ride the request and the plan is made at the cut. While it so holds it, the next emission after the ack (section T14) is the outgoing track's.
- **The seed.** On every skip-fade request (S > 0) the cut runs B's normalization seed itself, on the pacing thread, after the withdraw-or-flush split and before the ack, and the bridge withholds its post-ack copy of the seed (the offset reset's own `skipFadeFrames == 0` guard).
- **Under DIGITAL with DVC on.** Under DIGITAL with DVC on, the withdrawal holds B's entry unplaced, and the pacing thread moves it at the mix's first byte: to W into a louder track, to W + R into a quieter one (charter.C1(a)); span 0 moves it to W after the seed.
- **One rule, recorded, not a precedent:** a T14 route may run its seed inside the cut and withhold the post-ack copy; extending that to any other T14 route needs its own amendment.
- **Under HARDWARE.** Under HARDWARE with a usable volume control the withdrawal is the one without the hold flag (§TR6(b) item 6), capped at a still-pending crossfade's edge, and the cut installs the hand-over's queue entry carrying the outgoing state, so the DAC holds the outgoing level until the skip's edge (W, or W + R into a quieter track).
- **Edges at the cut.** The cut first settles the queue; then an edge at or behind the cut (the last guard before it) is kept and fires its step at its crossing, as the native FIFO keeps an entry at or below the cut; only edges beyond the cut are dropped, the cap applies at the first moved one, and the outgoing state is the first beyond-cut entry's, else `displayed`.

**§T15 — CUT-PRIMITIVE THREAD OWNERSHIP.**

*(a) Handshake discipline.* Any cut primitive that mutates the transport's source binding, reservoir state, or integrity surface MUST execute as a single pacing-thread-owned sequence. Cross-thread handshakes via `@Volatile` flags are forbidden for cut primitives. Engine-thread callers enqueue a request and await completion through a synchronous ack (`CompletableDeferred<T14Result>`), with a bounded timeout (healthy path ≤ milliseconds; 500ms defensive bound).

*(b) Cut body.* Each cut primitive defines its own cut body — §T15 constrains only the handshake shape, not the steps performed within. T14 resets frame/clock/counters + integrity state for a discontinuous transition. Drain-swap (§TR6) commits causal state (queue identity, Sealed Witness generation, source URI, ReplayGain re-seed, metadata) in a single pacing-thread atomic sequence (§TR6(a)); defers display state (offset, duration, scrobble, snapshot, transition event) to the audible boundary event (§TR6(b)); and rotates the Sealed Witness generation via `BumpIntegrityGenerationOnly` with byte-granular straddle split applied symmetrically to source_crc and transport_crc (§TR6(c)). Per-track Sealed Witness alignment is preserved across the drain-swap boundary; audio continuity preserved. §T15 is the common shell; each primitive fills its own kernel.

*(c) Post-suspension generation invariant.* Any bridge coroutine that captures `currentGeneration` at entry and subsequently suspends (via `await`, `withTimeoutOrNull`, `delay`, `.join()`, or any other suspension point) before writing coordinator state, scrobble state, ReplayGain state, or emitting transition events MUST discharge the staleness risk via one of two explicitly-chosen patterns:

- **Re-verify pattern.** Re-read `queueCoordinator.currentGeneration.get()` immediately before the state-write block. If the captured generation is no longer current, treat as no-op (equivalent to `T14Result.Superseded`). Used by: T14 post-ack re-check in `QueueEventBridge.executeQueueImmediateCutSwap`; `PrewarmController` lifecycle gates (`isGenerationCurrent` at each decision point).
- **Cancellation pattern.** The job holding the coroutine is stored on a `@Volatile var` that is cancelled (`job?.cancel()`) before a newer intent's coroutine is launched. The older coroutine dies at its next suspension point via `CancellationException`. State writes between suspensions rely on last-write-wins from the newer coroutine. Used by: `executeQueueStartTrack` via `queueStartTrackJob?.cancel()`. Valid only when state writes are idempotent or last-write-wins publication order is acceptable.

The choice between patterns is contextual: re-verify is mandatory when the writes are queue-state mutations (coordinator advance, scrobble transition event, RG re-seed) where a cancelled half-completion would leave observable partial state; cancellation is acceptable when the writes are session-initialization (active-track setters) where the newer intent's writes idempotently overwrite. *Exemption:* the skip-fade route's RG re-seed runs inside the T14 cut, pacing-thread-owned, before the ack and with no suspension between it and the request that carries it, so it is not a post-suspension write and the re-verify does not apply to it; every other RG re-seed is unchanged. A bridge coroutine that suspends without ONE of these two patterns is a latent race against generation drift.

**Scope compliance:** T14, seek, drain-swap (§TR6) — all pacing-thread-owned. Convolver/EQ/HeadroomApplier hot-swap, ReplayGain re-seed (except the skip-fade route's, which runs inside the T14 cut on the pacing thread), session start/stop — out of scope (do not mutate source binding, reservoir state, or integrity surface directly). No existing primitive requires a grandfather clause.

**Result sum type.** Handshake completion is a three-variant `T14Result`:
- **Success** — pacing thread proved the audible cut; engine-thread caller runs post-cut obligations.
- **Wedged(reason)** — transport failure, timeout, or unknown swappable type; engine-thread caller falls through to cold-start. Distinct from Superseded: Wedged is a failure to cut, not a replacement.
- **Superseded** — a later cut request replaced this one before drain; engine-thread caller takes no action. The superseding request's handshake will run obligations for the final track.

## §CP1–CP4 — Cut-request laws (corollaries of §T15)

**§CP1 — The cut request and its three results.** The request type is named `T14Request` for the law identifier (`queue.T14`), but the `Any`-typed `swappable` / `newSource` fields make it a de facto source-swap primitive that can accommodate future cut-primitive variants without type surgery. If a second distinct cut primitive ships, rename to `SourceSwapRequest` as a mechanical change.

```kotlin
internal data class T14Request(
    val swappable: Any,   // SwappableByteSource / SwappablePcmSource / SwappableDsdByteSource
    val newSource: Any,
    val newTargetFrames: Long,
    val ack: CompletableDeferred<T14Result>,
)
```

The three variants of `T14Result` are those of §T15 "Result sum type" (Success, Wedged, Superseded); this clause adds the rules for enqueue and for the bridge's handling of each.

```kotlin
private suspend fun enqueueAndAwait(req: T14Request, timeoutMs: Long): T14Result {
    val prior = _t14Request.getAndSet(req)
    // Supersede: prior was queued but not yet drained by pacing thread. Release
    // its awaiter with Superseded (NOT Wedged — distinct from transport failure).
    prior?.ack?.complete(T14Result.Superseded)
    return withTimeoutOrNull(timeoutMs) { req.ack.await() }
        ?: T14Result.Wedged("pacing thread did not acknowledge within ${timeoutMs}ms")
}
```

**`T14Result.Wedged` contract**: on Wedged, the bridge performs NONE of:
- `currentTrackGeneration` write
- `setTrackOffsetFrames(0L)`
- `setCurrentTrackDurationFrames(...)`
- `setActiveTrackUriString(...)`
- `queueCoordinator.commitImmediateCut(...)`
- Scrobble transition fire
- ReplayGain re-seed
- `EmitTransitionEvent(SAME_RENDER_REGIME)`

Only lawful path: `fallThroughToColdStart(...)` (existing doctrine — `_coldStartFallThroughPending` flag + trailing `PublishSnapshot`).

**`T14Result.Superseded` contract**: on Superseded, the bridge performs NONE of the Success obligations AND does NOT fall through to cold-start. The superseding request is already queued on `_t14Request`; its own bridge-event processing (separate coroutine resumption on its ack) will run the appropriate obligations against the final track. Treating Superseded as Wedged would trigger cold-start fall-through for every intermediate rapid-skip.

**Coordinator-state hygiene on Superseded — no action required.** Each `executeQueueImmediateCutSwap` call sets `_immediateCutPending = true` on `PlaybackQueueCoordinator`. That field is a flat `@Volatile Boolean`, not generation-keyed. Repeated `= true` sets during a rapid-skip chain are idempotent. The final Success path's generation-scoped `clearImmediateCutPending(finalGen)` discharges all accumulated sets in one clear. Intermediate Superseded branches need not — and MUST not — call `clearImmediateCutPending(staleGen)`: the generation guard in `PlaybackQueueCoordinator` would reject stale generations as no-ops, AND even if it didn't, clearing early would lift the gapless-suppression window before the final cut's audible completion. `rearmPrewarm` is likewise final-Success-only for the same reason. The Superseded branch is correctly a pure no-op (plus log).

**§CP2 — Two-slot observability.** `_t14Request` is the *queued* slot (enqueue → dequeue); `_inFlightRequest` is the *dequeued-but-not-yet-acked* slot (cut in progress). The pacing loop takes the queued request with `_t14Request.getAndSet(null)` and, before any step of the cut, stores it in `_inFlightRequest`, so the commit-pending window spans the full cut; its `finally` clears `_inFlightRequest`.

```kotlin
@Volatile private var _inFlightRequest: T14Request? = null
private val _t14Request: AtomicReference<T14Request?> = AtomicReference(null)
```

**§CP3 — The commit-pending window.** The commit-pending window is the disjunction of both slots, covering the strict superset `enqueue → ack` interval that the `isImmediateCutCommitPending` accessor reports. `isImmediateCutCommitPending` is backed by `_t14Request.get() != null || _inFlightRequest != null`: reading only `_t14Request` would deassert mid-cut and reintroduce the flash window. It is true from the moment `enqueueAndAwait` stores the request into `_t14Request` to the moment the pacing loop's `finally` clears `_inFlightRequest`. No mid-cut gap. Every snapshot-capture site reads the combined truth through the accessor itself — single source of truth, no duplicated disjunction at call sites — and the publication guard (`SessionLifecycleManager` coerce-to-zero while pending) remains load-bearing and correct.

**§CP4 — Stop-path drain.** `stop()` drains both slots, queued AND in-flight: each pending ack is completed with `T14Result.Wedged("session terminating")`, then `stopRequested = true`. `CompletableDeferred.complete()` is non-blocking and idempotent; pacing-thread cooperation is not required. Race-safe with the pacing thread's Success complete: whichever reaches the deferred first wins; the other is a no-op.

Both slots must be drained: if the pacing thread has already executed `_t14Request.getAndSet(null)` into its `pending` local and is mid-cut when `stop()` fires, the queued slot is already null — draining it alone releases nothing. The in-flight slot (`_inFlightRequest`) captures that interval, and `stop()` must hit it too.

1. After `stop()` drains the queued slot, the pacing thread MUST tolerate `_t14Request.getAndSet(null) == null` on its next T14-gate observation and do nothing. The gate's `if (pending != null) { ... }` guard satisfies this structurally.

2. After `stop()` completes an in-flight ack with `Wedged("session terminating")`, the pacing thread's subsequent `pending.ack.complete(Success)` at the end of the cut is a safe no-op (CompletableDeferred.complete idempotency). The bridge's awaiter resumes with whichever completion reached the deferred first — Wedged if stop won the race, Success if the cut finished first. Both orderings are lawful under session teardown.

3. The pacing thread's `finally { _inFlightRequest = null }` runs regardless of stop-race outcome. This is pure bookkeeping for `isImmediateCutCommitPending` observability; ack correctness is guaranteed independently by idempotent complete.
