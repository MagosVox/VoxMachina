/*
 * Vox Machina
 * Copyright (C) 2026 MagosVox
 *
 * This file is part of Vox Machina. Vox Machina is free software: you can
 * redistribute it and/or modify it under the terms of the GNU General
 * Public License, version 3 only, as published by the Free Software
 * Foundation, with the additional terms and the additional permission in
 * ADDITIONAL-TERMS.md.
 *
 * Vox Machina is distributed WITHOUT ANY WARRANTY; without even the implied
 * warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE. See the
 * GNU General Public License for more details.
 *
 * SPDX-License-Identifier: GPL-3.0-only
 */

package com.voxmachinaaudio.player.engine.queue

import android.util.Log
import com.voxmachinaaudio.player.audio.diagnostics.QueueSnapshot
import com.voxmachinaaudio.player.audio.diagnostics.TransitionActivityState
import com.voxmachinaaudio.player.engine.session.SessionOutcome
import com.voxmachinaaudio.player.engine.session.SessionPayload
import com.voxmachinaaudio.player.engine.workflow.OneFilePlaybackRequest
import java.util.concurrent.atomic.AtomicLong

/**
 * Pure event-driven state machine governing track sequencing.
 *
 * Sits above PlaybackCoordinator — decides which session.
 * PlaybackCoordinator decides how. Sub-charter Law L1.
 *
 * No Android dependencies. Fully testable on plain JVM.
 * Sub-charter Law L2.
 *
 * Generation authority: this coordinator owns [currentGeneration].
 * Incremented unconditionally on every skip, stop, and loop intent.
 * Sub-charter Laws G2, G3, S2.
 *
 * Transition commit paths (§TR6; `Doctrine/TRANSITION_CHARTER.md` T1; queue.TP4):
 * - SAME_RENDER_REGIME prewarm: deferred drain-swap via [QueueCommand.SwapSource] (§TR6).
 *   Current source drains to exhaustion; pending source auto-commits. No transport cycle.
 * - REGIME_BREAK prewarm: deferred to session termination, full transport cycle (queue.TP4).
 * - Skip with a live session: the queue.T14 immediate cut, unless T14 refuses or falls through.
 * - Cold start: [QueueCommand.StartTrack] with null pipeline (no prewarm).
 *
 * Law R3 note: "Mode change increments generation" applies to render mode
 * changes (Stable / Source Matching / 32-bit).
 * RepeatMode and ShuffleMode are queue navigation policy and do not
 * alter the render regime. They do not increment generation.
 */
class PlaybackQueueCoordinator(
    private val queueManager: QueueManager,
) {
    val currentGeneration = AtomicLong(0L)

    // This stays PREWARMED_HARD_CUT permanently and is never assigned; snapshot() projects CROSSFADE read-only while a Passage's mix sounds.
    private var _transitionPolicy: TransitionPolicy = TransitionPolicy.PREWARMED_HARD_CUT
    private var _prewarmContext: PrewarmContext = PrewarmContext.Idle
    private var _sessionActive: Boolean = false
    /**
     * @Volatile — written on coordinator Main thread (all onEvent handlers) AND from
     * the bridge IO coroutine via [rearmPrewarm] (queue.T14 post-cut obligation #1).
     * @Volatile ensures the write from the bridge IO thread is visible on the Main
     * thread in subsequent [handlePacingUpdate] reads. This avoids introducing
     * locks on the hot prewarm-check path.
     */
    @Volatile private var _prewarmTriggered: Boolean = false

    /**
     * Live "playback is within the prewarm tail" predicate, updated every [handlePacingUpdate].
     * Gates the cog transition-glow in [snapshot] so a stale or withdrawn prewarm latch cannot
     * keep the glow lit after a seek. Derived from the same two-phase remaining computation used
     * by the prewarm trigger (§SC7 drain / §SC13 emission). @Volatile — same cross-thread
     * rationale as [_prewarmTriggered].
     */
    @Volatile private var _inPrewarmWindow: Boolean = false

    /**
     * The generation at whose pacing tick the session's armed mix was sounding (the deployed position,
     * `framesEmitted - pipelineDepth`, inside the mix's audible span), else -1. Recomputed every [handlePacingUpdate] from
     * the live fact the session reports; [snapshot] projects CROSSFADE only while it names the current generation, so a
     * generation change withdraws it at once. Read-only derivation, as [_inPrewarmWindow]: [_transitionPolicy] is untouched.
     */
    @Volatile private var _crossfadeSoundingGeneration: Long = -1L
    private var _lastCommitPath: TransitionCommitPath? = null

    // queue.T14: set when an ImmediateCutSwap is emitted and awaiting commit
    // or cold-fall-through in the bridge. Natural-termination auto-advance must
    // early-return while this is true — otherwise two session resets race under the
    // same generation when the user taps at end-of-track.
    //
    // Written by:
    //   - coordinator on T14 emission, on the dispatching thread under queueLock (Main for the public queue API; the
    //     bridge's IO scope for the commit-window removal's boundary jump)
    //   - bridge (IO) on commit-success / cold-fall-through / stale-discard
    // Read by: coordinator (Main) in handleSessionTerminated.
    // @Volatile required for bridge-IO -> Main visibility.
    @Volatile private var _immediateCutPending: Boolean = false

    /**
     * The stale-rail guard's load epoch, incremented at every queue
     * replacement ([handlePlayQueue], right after `loadTracks`) and at every continuous current-track removal
     * ([handleRemoveTrack], right after `removeTrack`: the displayed queue still holds the removed entry). The bridge
     * records the value at each publish
     * ([QueueEventBridge]'s `publishedSnapshotLocked`) and compares: a published epoch below this one means the screen
     * still shows a queue that has been replaced or edited under a pending cut. Written only inside [onEvent] (the bridge calls it under its
     * queueLock); @Volatile so a cross-thread read is never stale.
     */
    @Volatile var queueLoadEpoch: Long = 0L
        private set

    /**
     * Cold-start fall-through in flight. Set by [QueueEventBridge.fallThroughToColdStart]
     * before dispatching `[StopSession, EmitTransitionEvent, StartTrack, PublishSnapshot]`; cleared
     * at the end of the same sequence. While true, [handleSessionTerminated]'s CANCELLED-branch
     * interim PublishSnapshot is suppressed so the final snapshot from the fall-through owns the
     * post-transition publication (mirrors the `_immediateCutPending` doctrine for T14).
     */
    @Volatile private var _coldStartFallThroughPending: Boolean = false

    fun setColdStartFallThroughPending(value: Boolean) {
        _coldStartFallThroughPending = value
    }

    /**
     * Set by engine when current session uses INTEGER_PASSTHROUGH pipeline.
     * Used for domain-aware routing in transition logic. Integer sessions
     * use [SwappableByteSource] for drain-swap (§TR6 integer domain).
     */
    @Volatile var integerBypassActive: Boolean = false

    /**
     * Session-config staleness flag for drain-swap
     * eligibility and non-DVC structural divergence deferral.
     *
     * Set by the engine when a structural divergence (DSD override, RG, fidelity policy,
     * HC1 fail-safe) causes the running session's captured render config to diverge from
     * the user's live intent. Cleared by the engine at session assembly (since the new session
     * now matches live state) or when the user toggles back to the session's captured state
     * (net-zero toggle).
     *
     * DVC dispatches immediate-rebuild via [QueueEvent.RestartCurrentAtPositionMs] rather than relying on this flag. Non-DVC consumers (DSD override, RG,
     * fidelity policy, HC1 fail-safe) retain next-track deferral through this flag.
     *
     * Consumed by [handlePrewarmUpdated] as an additional drain-swap eligibility
     * axis. When true, `SAME_RENDER_REGIME` prewarm Ready contexts are NOT
     * emitted as `SwapSource` — they are stored in `_prewarmContext` and the
     * track boundary falls through to [handleSessionTerminated]'s Ready branch,
     * which issues a `StartTrack` with the prewarmed payload via
     * TRANSPORT_CYCLE. The engine builds a new session using live DV state,
     * restoring next-track deferral semantics for the non-DVC structural divergences.
     * DVC bypasses this gate entirely via immediate-rebuild dispatch;
     * this flag has no DVC consumer.
     *
     * Axis independence: this is orthogonal to generation (§G1) and feasibility
     * (§R1). Generation tracks "is this context still the current intent";
     * feasibility tracks "is transport reconfiguration required"; this flag
     * tracks "does the running session's config still match live intent".
     * All three must pass for a drain-swap to commit.
     *
     * Why Law L2 is preserved: the coordinator holds this as a pure `@Volatile`
     * field written by the engine and read by the state machine. The coordinator
     * makes no calls out to the engine — it only reads the pushed state during
     * its existing event-handling flow. JVM-testable: set the field in a test,
     * observe the drain-swap decision.
     */
    @Volatile var structuralConfigStale: Boolean = false

    fun onEvent(event: QueueEvent): List<QueueCommand> = when (event) {
        is QueueEvent.PlayQueue -> handlePlayQueue(event)
        is QueueEvent.SkipNext -> handleSkipNext()
        is QueueEvent.SkipPrevious -> handleSkipPrevious(event.elapsedMs)
        is QueueEvent.Stop -> handleStop()
        is QueueEvent.SetRepeatMode -> handleSetRepeatMode(event.mode)
        is QueueEvent.SetShuffleMode -> handleSetShuffleMode(event.mode)
        is QueueEvent.PrewarmUpdated -> handlePrewarmUpdated(event.context)
        is QueueEvent.SessionTerminated -> handleSessionTerminated(event)
        is QueueEvent.PacingUpdate -> handlePacingUpdate(event)
        is QueueEvent.RestartCurrentAtFrame -> handleRestartCurrentAtFrame(event)
        is QueueEvent.RestartCurrentAtPositionMs -> handleRestartCurrentAtPositionMs(event)
        is QueueEvent.AppendTracks -> handleAppendTracks(event.tracks)
        is QueueEvent.InsertAfterCurrent -> handleInsertAfterCurrent(event.tracks)
        is QueueEvent.JumpTo -> handleJumpTo(event.rawIndex, event.pointerReturned)
        is QueueEvent.WithdrawnCommitBoundary -> handleWithdrawnCommitBoundary(event)
        is QueueEvent.RemoveTrack -> handleRemoveTrack(event.rawIndex, event.continuous)
        is QueueEvent.RemoveTrackByEntryId -> handleRemoveTrackByEntryId(event.entryId, event.continuous)
        is QueueEvent.MoveTrack -> handleMoveTrack(event.fromDisplay, event.toDisplay)
    }

    fun snapshot(): QueueSnapshot {
        val queueSnap = queueManager.snapshot()

        // Derive UI-facing transition activity from coordinator fields.
        // Pure read-only projection — not a new state machine.
        val activity = when {
            // Gate the glow to the live in-tail predicate.
            // A stale or withdrawn prewarm latch cannot keep the glow lit after a seek —
            // _inPrewarmWindow is false within ~one pacing tick of leaving the prewarm tail.
            // The SWAP_ARMED / TRANSPORT_CYCLE_PENDING / PREWARMING sub-states below are
            // only reached while genuinely in-tail, preserving the drain-swap-vs-regime-break
            // distinction for the UI.
            !_inPrewarmWindow -> TransitionActivityState.INACTIVE

            // Swap armed: prewarm consumed, source staged, session draining
            _prewarmTriggered && _prewarmContext is PrewarmContext.Idle && _sessionActive
                -> TransitionActivityState.SWAP_ARMED

            // Transport cycle pending: Ready context is waiting for session end
            // rather than being committed via drain-swap. Two entry paths:
            //   1. REGIME_BREAK feasibility (transport reconfiguration required)
            //   2. SAME_RENDER_REGIME feasibility BUT structuralConfigStale=true
            //      (drain-swap rejected because the
            //      running session's captured mode config is stale vs live
            //      intent, so the Ready waits for TRANSPORT_CYCLE handoff)
            _prewarmContext is PrewarmContext.Ready
                && ((_prewarmContext as PrewarmContext.Ready).feasibility == TransitionFeasibility.REGIME_BREAK
                    || structuralConfigStale)
                -> TransitionActivityState.TRANSPORT_CYCLE_PENDING

            // Prewarm in progress (building or ready, not yet consumed)
            _prewarmContext is PrewarmContext.Building
                || _prewarmContext is PrewarmContext.Ready
                -> TransitionActivityState.PREWARMING

            else -> TransitionActivityState.INACTIVE
        }

        val (displayEntries, currentDisplayIdx) = queueManager.displayOrderSnapshot()

        return QueueSnapshot(
            currentIndex = queueSnap.currentIndex,
            queueSize = queueSnap.tracks.size,
            currentTrack = queueManager.currentTrack(),
            nextTrack = queueManager.nextTrack(),
            previousTrack = queueManager.previousTrack(),
            repeatMode = queueSnap.repeatMode,
            shuffleMode = queueSnap.shuffleMode,
            transitionPolicy = if (_crossfadeSoundingGeneration == currentGeneration.get()) TransitionPolicy.CROSSFADE else _transitionPolicy,
            prewarmState = _prewarmContext::class.simpleName ?: "Unknown",
            transitionFeasibility = (_prewarmContext as? PrewarmContext.Ready)?.feasibility,
            lastCommitPath = _lastCommitPath,
            currentGeneration = currentGeneration.get(),
            transitionActivity = activity,
            displayOrder = displayEntries,
            currentDisplayIndex = currentDisplayIdx,
        )
    }


    /**
     * The T14 emit tail (one copy of the flag discipline for [handleJumpTo],
     * [handlePlayQueue] and [handleRemoveTrack]): arms the prewarm latch and the immediate-cut flag, and adds [QueueCommand.ImmediateCutSwap].
     * The caller has already bumped the generation to [gen] and cleared both flags.
     */
    private fun emitImmediateCut(
        commands: MutableList<QueueCommand>,
        fromTrack: OneFilePlaybackRequest?,
        toTrack: OneFilePlaybackRequest,
        gen: Long,
    ) {
        _prewarmTriggered = true
        _immediateCutPending = true
        commands.add(QueueCommand.ImmediateCutSwap(
            fromTrack = fromTrack,
            toTrack = toTrack,
            generation = gen,
        ))
    }

    /**
     * With `keepOrder` the queue is not replaced: the pointer moves to the start index ([QueueManager.resumeAt]).
     *
     * A [QueueEvent.PlayQueue] with `continuous` while a session is active replaces the
     * queue and cuts by T14 ([emitImmediateCut]): `fromTrack` is read before the load, no `StopSession`, the session
     * stays active, the new queue's snapshot is NOT published here (it is deferred to the cut, as in [handleSkipNext]:
     * the screen keeps the old queue and the sounding track until `commitImmediateCut` or a cold fall-through publishes;
     * the bridge's stale-rail guard drops index-addressed edits meanwhile), and picking the
     * sounding track again is not short-circuited. With no current track before or after the load it stops (`StopSession`)
     * and takes the cold tail, so nothing plays on over an empty queue. Otherwise: the ordinary cold start.
     *
     * Display parity: `fromTrack` is [QueueEvent.PlayQueue.fromOverride] (the track
     * the listener hears, captured at the tap) when given, else the queue's current track before the load. So the
     * listening record closes the sounding track's play even when the pointer return failed and the pointer names a
     * committed track that never sounded.
     */
    private fun handlePlayQueue(event: QueueEvent.PlayQueue): List<QueueCommand> {
        val commands = mutableListOf<QueueCommand>()
        val continuous = event.continuous && _sessionActive
        val cutFrom = if (continuous) event.fromOverride ?: queueManager.currentTrack() else null

        if (_sessionActive && !continuous) {
            commands.add(QueueCommand.StopSession)
            _sessionActive = false
        }

        cancelPrewarm(commands)

        // New queue is a new playback intent — increment generation
        val gen = currentGeneration.incrementAndGet()
        _prewarmTriggered = false
        // Any gen-bump entry point that structurally invalidates in-flight T14s
        // without emitting its own T14 must clear _immediateCutPending. Otherwise
        // an in-flight T14 captured at the old gen will DISCARD_STALE (which is
        // a generation-guarded no-op clear), leaving the flag pinned true forever
        // and silently suppressing the next natural auto-advance.
        _immediateCutPending = false

        if (event.keepOrder) queueManager.resumeAt(event.startIndex)
        else queueManager.loadTracks(event.tracks, event.startIndex)
        queueLoadEpoch++  // The displayed queue (if any) is now stale until the next publish.

        if (continuous) {
            val cutTo = queueManager.currentTrack()
            if (cutTo != null && cutFrom != null) {
                // Snapshot deferred to cut-time (bridge calls commitImmediateCut), as handleSkipNext.
                emitImmediateCut(commands, cutFrom, cutTo, gen)
                return commands
            }
            commands.add(QueueCommand.StopSession)
            _sessionActive = false
        }

        val track = queueManager.currentTrack() ?: return commands

        // Start first track (cold start — no pre-warm for first track)
        commands.add(QueueCommand.StartTrack(track, null, gen))
        _sessionActive = true

        commands.add(QueueCommand.PublishSnapshot(snapshot()))
        return commands
    }

    private fun handleSkipNext(): List<QueueCommand> {
        val commands = mutableListOf<QueueCommand>()

        // Law S2: increment generation unconditionally
        val gen = currentGeneration.incrementAndGet()

        cancelPrewarm(commands)
        _prewarmTriggered = false
        // Unconditional clear at gen-bump time.
        // Any prior in-flight T14 is now structurally invalidated — its DISCARD_STALE
        // clear is a no-op by design. The T14 emission branch below re-sets to true.
        _immediateCutPending = false

        val fromTrack = queueManager.currentTrack()

        // Advance queue (same as before) so the pointer is correct regardless of
        // whether the immediate cut succeeds or falls back to cold-start.
        queueManager.advance()
        val toTrack = queueManager.currentTrack()

        // queue.T14: if a session is active, attempt transport-continuous immediate cut.
        // The queue pointer has already been advanced above. The bridge's commitImmediateCut
        // calls advanceTo(toTrack) which is idempotent (pointer already there).
        // If the build falls through to cold-start, fallThroughToColdStart also uses
        // advanceTo(toTrack) for identity-based safety.
        if (_sessionActive && toTrack != null) {
            // Suppress natural-advance prewarm during the inline build window.
            _prewarmTriggered = true
            _immediateCutPending = true
            commands.add(QueueCommand.ImmediateCutSwap(
                fromTrack = fromTrack,
                toTrack = toTrack,
                generation = gen,
            ))
            // Note: _sessionActive remains true — the session keeps running.
            // Snapshot deferred to cut-time (bridge calls commitImmediateCut).
            return commands
        }

        // No active session (or no toTrack): cold-start.

        if (toTrack != null) {
            // Law D3: emit transition event before snapshot
            // Feasibility UNKNOWN — skip does not compute feasibility (no pre-warm)
            _lastCommitPath = TransitionCommitPath.COLD_START
            commands.add(QueueCommand.EmitTransitionEvent(TrackTransitionEvent(
                fromTrack = fromTrack,
                toTrack = toTrack,
                transitionType = _transitionPolicy,
                feasibility = TransitionFeasibility.UNKNOWN,
                commitPath = TransitionCommitPath.COLD_START,
                generation = gen,
                timestampMs = System.currentTimeMillis(),
            )))

            commands.add(QueueCommand.StartTrack(toTrack, null, gen))
            _sessionActive = true
        }

        commands.add(QueueCommand.PublishSnapshot(snapshot()))
        return commands
    }

    private fun handleSkipPrevious(elapsedMs: Long): List<QueueCommand> {
        val commands = mutableListOf<QueueCommand>()

        // Law S2: increment generation unconditionally
        val gen = currentGeneration.incrementAndGet()

        cancelPrewarm(commands)
        _prewarmTriggered = false
        // Unconditional clear at gen-bump time.
        // T14 emission branch below re-sets to true.
        _immediateCutPending = false

        val fromTrack = queueManager.currentTrack()
        // Advance (retreat) the queue pointer. The elapsedMs threshold logic lives here:
        // if elapsed > PREVIOUS_TRACK_THRESHOLD_MS the pointer stays at current (restart intent).
        queueManager.retreat(elapsedMs)
        val toTrack = queueManager.currentTrack()

        // queue.T14: if a session is active, attempt transport-continuous immediate cut.
        // The queue pointer has already been moved by retreat() above. The bridge's
        // commitImmediateCut calls advanceTo(toTrack) which is idempotent (track already current).
        if (_sessionActive && toTrack != null) {
            // Suppress natural-advance prewarm during the inline build window.
            _prewarmTriggered = true
            _immediateCutPending = true
            commands.add(QueueCommand.ImmediateCutSwap(
                fromTrack = fromTrack,
                toTrack = toTrack,
                generation = gen,
            ))
            // Note: _sessionActive remains true — the session keeps running.
            // Snapshot deferred to cut-time (bridge calls commitImmediateCut).
            return commands
        }

        // No active session (or no toTrack): stop session and cold-start.
        if (_sessionActive) {
            commands.add(QueueCommand.StopSession)
            _sessionActive = false
        }

        if (toTrack != null) {
            // Feasibility UNKNOWN — skip does not compute feasibility (no pre-warm)
            _lastCommitPath = TransitionCommitPath.COLD_START
            commands.add(QueueCommand.EmitTransitionEvent(TrackTransitionEvent(
                fromTrack = fromTrack,
                toTrack = toTrack,
                transitionType = _transitionPolicy,
                feasibility = TransitionFeasibility.UNKNOWN,
                commitPath = TransitionCommitPath.COLD_START,
                generation = gen,
                timestampMs = System.currentTimeMillis(),
            )))

            commands.add(QueueCommand.StartTrack(toTrack, null, gen))
            _sessionActive = true
        }

        commands.add(QueueCommand.PublishSnapshot(snapshot()))
        return commands
    }

    private fun handleStop(): List<QueueCommand> {
        val commands = mutableListOf<QueueCommand>()

        currentGeneration.incrementAndGet()

        cancelPrewarm(commands)
        _prewarmTriggered = false
        // Stop bumps generation and structurally invalidates any in-flight T14
        // WITHOUT emitting its own T14 replacement. Any racing T14 captured at
        // the old gen will DISCARD_STALE — a generation-guarded no-op clear —
        // leaving the flag pinned true. Next Play + natural SessionTerminated
        // would be silently suppressed. Clear unconditionally here; any still-
        // racing coroutine has already captured the old generation and its
        // terminal clear paths will be no-ops (correct).
        _immediateCutPending = false

        if (_sessionActive) {
            commands.add(QueueCommand.StopSession)
            _sessionActive = false
        }

        commands.add(QueueCommand.PublishSnapshot(snapshot()))
        return commands
    }

    private fun handleSetRepeatMode(mode: RepeatMode): List<QueueCommand> {
        queueManager.setRepeatMode(mode)
        return listOf(QueueCommand.PublishSnapshot(snapshot()))
    }

    private fun handleSetShuffleMode(mode: ShuffleMode): List<QueueCommand> {
        queueManager.setShuffleMode(mode)
        return listOf(QueueCommand.PublishSnapshot(snapshot()))
    }

    private fun handlePrewarmUpdated(context: PrewarmContext): List<QueueCommand> {
        // Generation guard: reject stale contexts delivered after a skip/stop
        // incremented the generation. The PrewarmController's StateFlow collector
        // can race with skip handlers — a stale Building/Ready arriving after
        // cancelPrewarm() overwrites the clean Idle and produces a phantom
        // PREWARMING glow that persists until the next user-initiated transition.
        val staleGeneration = when (context) {
            is PrewarmContext.Building -> context.generation != currentGeneration.get()
            is PrewarmContext.Ready -> context.generation != currentGeneration.get()
            is PrewarmContext.Failed -> context.generation != currentGeneration.get()
            PrewarmContext.Idle -> false
        }
        if (staleGeneration) {
            Log.d("QueueCoordinator", "handlePrewarmUpdated: stale ${context::class.simpleName} " +
                "(gen=${(context as? PrewarmContext.Building)?.generation
                    ?: (context as? PrewarmContext.Ready)?.generation
                    ?: (context as? PrewarmContext.Failed)?.generation} " +
                "!= current=${currentGeneration.get()})")
            return emptyList()
        }

        // The late-result target check: a Building, Ready or Failed whose target entry is
        // no longer the true next track was aimed at the old next track by an edit that landed while it was in flight.
        // It is dropped. When the tracked context is that same stale attempt (same target), or nothing newer is tracked
        // (Idle with the latch clear: the edit withdrew it), the context and latch are cleared with it
        // ([withdrawPrewarmIntent]), so a Ready dropped here cannot wedge the context
        // and pacingPrewarmCommands re-fires for the true next track, and its payload is released (CancelPrewarm,
        // direct: the guarded helper would no-op on an Idle context). Otherwise a newer Building, or a swap staged for
        // the true next (Idle with the latch held), is tracked: it is left alone and the late result is ignored (a newer
        // attempt's start already released the older payload). A null target (a context built outside the coordinator's
        // BeginPrewarm) carries no claim and is not checked.
        val targetEntryId = targetEntryIdOf(context)
        if (targetEntryId != null && targetEntryId != queueManager.trueNextEntryId()) {
            Log.d("QueueCoordinator", "handlePrewarmUpdated: ${context::class.simpleName} targets entry $targetEntryId, " +
                "not the true next (${queueManager.trueNextEntryId()}) - dropped")
            // CancelPrewarm is issued only when the stale attempt is the tracked one (or nothing newer is), so it
            // cancels no newer attempt.
            if (!withdrawStalePrewarm(targetEntryId)) return emptyList()
            return listOf(QueueCommand.CancelPrewarm)
        }

        _prewarmContext = context

        // §TR6: Deferred drain-swap when pre-warm is Ready + SAME_RENDER_REGIME.
        // The engine stages the new source as pending; the current source drains to
        // exhaustion before the swap auto-commits (§PS2 — extend on commit only).
        // Queue advance and TrackTransitionEvent deferred to commitDrainSwap().
        //
        // Drain-swap eligibility (four axes, all must pass):
        //   1. SAME_RENDER_REGIME feasibility (§R1 — transport reuse lawful)
        //   2. Matching generation (§G1 — context is still current intent)
        //   3. Active session (there's something to swap into)
        //   4. !structuralConfigStale (next-track deferral for non-DVC structural divergences —
        //      DSD override, RG, fidelity policy, HC1. DVC bypasses this gate entirely via
        //      immediate-rebuild dispatch (RestartCurrentAtPositionMs).)
        //
        // All payload types are eligible.
        // The engine routes to the correct swappable source based on payload type.
        //
        // Domain consistency check: the prewarmed payload domain must match the active
        // session domain. Cross-domain transitions (e.g., float→integer, PCM→DSD) are
        // caught by regime mismatch (different payloadFormat → REGIME_BREAK).
        if (context is PrewarmContext.Ready
            && context.feasibility == TransitionFeasibility.SAME_RENDER_REGIME
            && context.generation == currentGeneration.get()
            && _sessionActive
            && !structuralConfigStale  // non-DVC structural divergences deferred to next track
            && _prewarmTriggered  // Reject a Ready whose
            // intent the SR branch already withdrew (_prewarmTriggered==false, gen still current).
            // Without this guard, a late Ready racing the SR's cooperative job-cancel would stage
            // a swap that is superseded by the re-armed prewarm. The refused late Ready has already
            // been stored at _prewarmContext above and falls through; with the context Ready and the
            // latch false, neither fire arm runs and the SR branch cannot reset it (it needs Idle),
            // so gapless is lost for that boundary. Nothing leaks (the payload is reclaimed on a
            // generation bump, or consumed at session end). The late-result target check above cures only the edit-
            // withdrawal cause of this wedge, where it drops the late Ready and clears the context and latch).
            // Legitimate in-tail swaps always have _prewarmTriggered==true;
            // generation-bump withdrawals are already caught by the generation guard above.
        ) {
            val fromTrack = queueManager.currentTrack()
            val toTrack = context.request
            val gen = context.generation

            // Deferred source swap (§TR6) — no StopSession, no transport cycle.
            // Queue advance and transition event fire on commit, not here.
            val commands = mutableListOf<QueueCommand>()
            commands.add(QueueCommand.SwapSource(
                fromTrack = fromTrack,
                request = toTrack,
                payload = context.payload,
                generation = gen,
                targetFrames = context.targetFrames,
                fileDurationMs = context.fileDurationMs,
                sourceMetadata = context.sourceMetadata,
                // Carry the decoder ACTUALLY built forward
                // alongside sourceMetadata (mirrors StartTrack.prewarmIntegerDecoderPath).
                decoderPath = context.decoderPath,
                wideOutputTargetSnapshot = context.wideOutputTargetSnapshot,
                // fromTrack's own entry, read in the same hold as fromTrack.
                fromEntryId = queueManager.currentEntryId(),
                // The staged target's entry, for the bridge's staging re-verify.
                toEntryId = context.targetEntryId,
            ))

            _prewarmContext = PrewarmContext.Idle
            // Keep _prewarmTriggered = true — swap is pending, no new prewarm
            // needed until the commit advances the pointer and re-arms for the track after the new current.

            // Publish snapshot so SWAP_ARMED is observable.
            // Without this, transitionActivity = SWAP_ARMED exists in snapshot()
            // but the UI never sees it (no PublishSnapshot in the command list).
            commands.add(QueueCommand.PublishSnapshot(snapshot()))

            return commands
        }

        // REGIME_BREAK or non-Ready: store context, wait for session termination
        return listOf(QueueCommand.PublishSnapshot(snapshot()))
    }

    /**
     * §SC14: Re-arm prewarm after a pipeline transition.
     *
     * Call sites, all on the queue.T14 immediate-cut path (bridge IO coroutine): the post-cut
     * obligation after the pacing thread acks with
     * [com.voxmachinaaudio.player.engine.session.T14Result.Success], the stale-generation
     * ack branch, and the cold-start fall-through. Each closes the suppression window opened in
     * [handleSkipNext] / [handleSkipPrevious].
     *
     * The drain-swap commit is NOT a call site: [commitDrainSwap] clears the latch in the same
     * `queueLock` hold as `advanceTo`, so no tick sees it cleared with the pointer on the
     * outgoing track.
     *
     * Omission on the immediate-cut path permanently breaks gapless on every subsequent
     * track after a skip ([handlePacingUpdate] never re-arms BeginPrewarm).
     *
     * @Volatile on [_prewarmTriggered] ensures this write (from IO thread)
     * is visible on Main thread in subsequent [handlePacingUpdate] reads.
     */
    fun rearmPrewarm() {
        _prewarmTriggered = false
    }

    private fun targetEntryIdOf(context: PrewarmContext): Long? = when (context) {
        is PrewarmContext.Building -> context.targetEntryId
        is PrewarmContext.Ready -> context.targetEntryId
        is PrewarmContext.Failed -> context.targetEntryId
        PrewarmContext.Idle -> null
    }

    /**
     * Withdraw the prewarm intent ONLY when it is the stale one. [staleTargetEntryId] is
     * the target of a prewarm result or staged swap that is no longer the true next track. The tracked state is
     * withdrawn ([withdrawPrewarmIntent]) when the tracked context targets that same stale entry, or when nothing newer
     * is tracked (Idle with the latch clear: an edit already withdrew it). A newer Building, or a swap staged for the
     * true next track (Idle with the latch held), is left alone. Returns whether it withdrew. The one guard shared by
     * the late-result drop and the bridge's staging refusal. **Call under `QueueEventBridge.queueLock`.**
     */
    fun withdrawStalePrewarm(staleTargetEntryId: Long): Boolean {
        val tracked = _prewarmContext
        val withdraws = targetEntryIdOf(tracked) == staleTargetEntryId ||
            (tracked is PrewarmContext.Idle && !_prewarmTriggered)
        if (withdraws) withdrawPrewarmIntent()
        return withdraws
    }

    /**
     * Withdraw the prewarm intent. Clears the prewarm latch AND the prewarm context, so
     * [pacingPrewarmCommands] re-fires for the true next track on its next tick (it needs an Idle context and a clear
     * latch). Unlike [cancelPrewarm] it acts whatever the context is: a staged swap leaves it Idle with the latch held.
     * The one writer of that pair for a withdrawal: the bridge's edit-time helper and the staging re-verify call it,
     * as does the late-result drop. Bumps no generation and no epoch. **Call under `QueueEventBridge.queueLock`.**
     */
    fun withdrawPrewarmIntent() {
        _prewarmTriggered = false
        _prewarmContext = PrewarmContext.Idle
    }

    /** True while a queue.T14 immediate cut is in flight. The bridge's edit-time helper does not withdraw then. */
    val isImmediateCutPending: Boolean get() = _immediateCutPending

    /** queue.T14: clear the immediate-cut pending flag. Called by the bridge
     *  at every terminal path of ImmediateCutSwap (commit success, cold fall-through,
     *  stale discard).
     *
     *  The clear is guarded by
     *  the caller's captured generation. A DISCARD_STALE from an older in-flight T14
     *  must NOT clear the flag that a newer, still-in-flight T14 is relying on. Rule:
     *  clear only if the caller's generation is >= the current generation. For
     *  DISCARD_STALE the captured generation is strictly less than currentGeneration
     *  (that is why it was discarded), so the clear is a no-op — correct. For SUCCESS
     *  and FAIL_COLD_START the captured generation equals currentGeneration at
     *  completion time (no newer skip has raced past), so the clear fires — correct.
     */
    fun clearImmediateCutPending(generation: Long) {
        if (generation >= currentGeneration.get()) {
            _immediateCutPending = false
        }
    }

    /**
     * queue.T14 — Advance the queue and emit the transition event at immediate-cut
     * commit time. Called by the bridge IO coroutine after the pacing thread acks
     * the T14 request with [com.voxmachinaaudio.player.engine.session.T14Result.Success].
     *
     * Symmetric with [commitDrainSwap]: advances queue by identity, emits
     * [QueueCommand.EmitTransitionEvent] + [QueueCommand.PublishSnapshot].
     * Returns the commands the bridge must execute.
     *
     * If [toTrack] has vanished from the queue (user removed it between tap and commit),
     * voids the transition and returns [QueueCommand.StopSession] + snapshot — same
     * safety valve as [commitDrainSwap].
     */
    fun commitImmediateCut(
        fromTrack: OneFilePlaybackRequest?,
        toTrack: OneFilePlaybackRequest,
        generation: Long,
    ): List<QueueCommand> {
        // §SC24 pattern: advance by identity. For next-skip, this moves the pointer
        // to toTrack. For prev-skip, retreat() already moved the pointer — advanceTo
        // is idempotent (sets pointer to the same index it already holds).
        if (!queueManager.advanceTo(toTrack)) {
            Log.w("QueueCoordinator", "commitImmediateCut: toTrack not found, voiding cut — stopping session")
            _sessionActive = false
            return listOf(QueueCommand.StopSession, QueueCommand.PublishSnapshot(snapshot()))
        }
        // Re-assert session liveness — queue.T14 keeps the session alive; a late natural
        // SessionTerminated from a race at tap time is overridden here.
        _sessionActive = true
        _lastCommitPath = TransitionCommitPath.SOURCE_SWAP

        val commands = mutableListOf<QueueCommand>()
        // queue.D3: EmitTransitionEvent before PublishSnapshot.
        commands.add(QueueCommand.EmitTransitionEvent(TrackTransitionEvent(
            fromTrack = fromTrack,
            toTrack = toTrack,
            transitionType = _transitionPolicy,
            feasibility = TransitionFeasibility.SAME_RENDER_REGIME,
            commitPath = TransitionCommitPath.SOURCE_SWAP,
            generation = generation,
            timestampMs = System.currentTimeMillis(),
        )))
        commands.add(QueueCommand.PublishSnapshot(snapshot()))
        return commands
    }

    /** §SC16: Restart current track at a specific position. */
    private fun handleRestartCurrentAtFrame(event: QueueEvent.RestartCurrentAtFrame): List<QueueCommand> {
        val gen = currentGeneration.incrementAndGet()
        // Cold-start-class entry invalidates any
        // in-flight T14 without issuing its own. Unconditional clear.
        _immediateCutPending = false
        val currentTrack = queueManager.currentTrack() ?: return emptyList()
        val commands = mutableListOf<QueueCommand>()
        commands.add(QueueCommand.StopSession)
        commands.add(QueueCommand.StartTrack(
            request = currentTrack,
            payload = null,
            generation = gen,
            seekFrame = event.trackRelativeFrame,
        ))
        _sessionActive = true
        _prewarmTriggered = false
        _prewarmContext = PrewarmContext.Idle
        commands.add(QueueCommand.PublishSnapshot(snapshot()))
        return commands
    }

    /**
     * §SC16: Restart current track at a wallclock-ms position.
     *
     * Mirrors [handleRestartCurrentAtFrame] but carries the position in milliseconds
     * rather than frames. Conversion to frames is deferred to adopt-time in
     * [SessionLifecycleManager] using the NEW session's sample rate — pre-conversion
     * at the dispatch site is forbidden (would produce catastrophic mis-seek across
     * DSD-Native↔PCM domain changes).
     *
     * [QueueCommand.CancelPrewarm] is emitted FIRST in the returned list so the bridge
     * executes [QueueEventBridge.executeQueueCancelPrewarm] before StopSession + StartTrack.
     * This cancels both `prewarmJob` (build coroutine) and `prewarmController` (state machine
     * + Ready payload). Generation bump (§G1) provides backstop for any late
     * [QueueEvent.PrewarmUpdated] arriving from a coroutine that completed during the cancel.
     */
    private fun handleRestartCurrentAtPositionMs(
        event: QueueEvent.RestartCurrentAtPositionMs,
    ): List<QueueCommand> {
        val gen = currentGeneration.incrementAndGet()
        // Cold-start-class entry invalidates any in-flight T14 without issuing its own.
        _immediateCutPending = false
        val currentTrack = queueManager.currentTrack() ?: return emptyList()
        val commands = mutableListOf<QueueCommand>()
        // CancelPrewarm FIRST — best-effort prewarm cancellation. cancelPrewarm() is conditional
        // on _prewarmContext != Idle and may miss a narrow StateFlow propagation window where
        // prewarmJob is alive but _prewarmContext has not yet observed Building. The load-bearing
        // race-correctness primitive is the §G1 generation bump above (line 777): late
        // PrewarmUpdated events from a stale-generation coroutine are filtered at handlePrewarmUpdated.
        // The CancelPrewarm command, when emitted, also routes through executeQueueCancelPrewarm
        // to cancel prewarmJob + prewarmController — the optimization, not the correctness gate.
        cancelPrewarm(commands)
        commands.add(QueueCommand.StopSession)
        commands.add(QueueCommand.StartTrack(
            request = currentTrack,
            payload = null,
            generation = gen,
            seekPositionMs = event.positionMs,
        ))
        _sessionActive = true
        _prewarmTriggered = false
        _prewarmContext = PrewarmContext.Idle
        commands.add(QueueCommand.PublishSnapshot(snapshot()))
        return commands
    }

    /**
     * §G2a — **MUST be called under `QueueEventBridge.queueLock`.**
     * Mutates non-thread-safe coordinator/[QueueManager] state ([queueManager.advanceTo],
     * `_lastCommitPath`, `_prewarmTriggered`) on the pacing thread; concurrent Main-thread
     * mutators ([commitImmediateCut], `onEvent`) serialize on the same lock. The sole call
     * site ([QueueEventBridge.commitCallback]) wraps this in `synchronized(queueLock)`; the
     * §PS3 Capture-Clear-Invoke releases `pendingLock` before the callback fires, so no
     * `pendingLock → queueLock` inversion is reachable. (Prose lock contract per the codebase
     * idiom, e.g. [PacedStreamingSession] commitGuardLock note — not a synthetic annotation.)
     */
    fun commitDrainSwap(
        fromTrack: OneFilePlaybackRequest?,
        toTrack: OneFilePlaybackRequest,
        generation: Long,
    ): List<QueueCommand> {
        // §SC24: Advance by identity, not position. Handles shuffle/reorder between Phase A and B.
        if (!queueManager.advanceTo(toTrack)) {
            // §SC24: Track vanished — void transition, kill session. The latch stays held: the StopSession's
            // non-natural termination releases it (handleSessionTerminated), so no tick prewarms meanwhile.
            Log.w("QueueCoordinator", "commitDrainSwap: toTrack not found, voiding transition")
            return listOf(QueueCommand.StopSession, QueueCommand.PublishSnapshot(snapshot()))
        }
        _lastCommitPath = TransitionCommitPath.SOURCE_SWAP
        _prewarmTriggered = false

        val commands = mutableListOf<QueueCommand>()
        commands.add(QueueCommand.EmitTransitionEvent(TrackTransitionEvent(
            fromTrack = fromTrack,
            toTrack = toTrack,
            transitionType = _transitionPolicy,
            feasibility = TransitionFeasibility.SAME_RENDER_REGIME,
            commitPath = TransitionCommitPath.SOURCE_SWAP,
            generation = generation,
            timestampMs = System.currentTimeMillis(),
        )))
        commands.add(QueueCommand.PublishSnapshot(snapshot()))
        return commands
    }

    private fun handleSessionTerminated(event: QueueEvent.SessionTerminated): List<QueueCommand> {
        // queue.T14: an ImmediateCutSwap is in-flight; bridge owns the commit.
        // Auto-advancing here would emit a second session reset at the same generation.
        // The bridge will clear the flag and publish a snapshot when it commits (success)
        // or falls through to cold-start.
        //
        // Only COMPLETED (natural end) is a "suppress while T14 races to commit"
        // condition. ERROR / CANCELLED / PAUSE_DRAIN_FAILURE are unambiguous session
        // failures that must flow through the normal handler so _sessionActive and
        // _prewarmTriggered get cleaned up. The in-flight T14 will correctly see a
        // null session at commit time and FAIL_COLD_START (the intended recovery,
        // not a race — the bridge's cold-start will re-arm onto the new device state).
        if (_immediateCutPending && event.outcome == SessionOutcome.COMPLETED) {
            return listOf(QueueCommand.PublishSnapshot(snapshot()))
        }

        _sessionActive = false
        // A session's end withdraws the derived crossfade label at once, on every termination
        // branch, before any snapshot publishes (a non-natural end bumps no generation and stops the ticks).
        _crossfadeSoundingGeneration = -1L
        val commands = mutableListOf<QueueCommand>()

        // SessionOutcome.SKIPPED is the engine-side dead-URI /
        // probe-failure / pipeline-build-failure auto-advance signal. Treated identically
        // to COMPLETED for queue progression (same auto-advance machinery below), but
        // distinct from COMPLETED above so it is NOT swallowed by the `_immediateCutPending`
        // suppression guard (which is correct for natural track-end while T14 races to commit,
        // but wrong for honest engine failure).
        if (event.outcome != SessionOutcome.COMPLETED && event.outcome != SessionOutcome.SKIPPED) {
            // Non-natural termination — queue does not auto-advance
            _prewarmTriggered = false
            // Suppress interim snapshot while cold-start fall-through is
            // orchestrating the transition. The fall-through's trailing PublishSnapshot
            // (mirrors commitImmediateCut discipline) owns the post-transition publication.
            if (!_coldStartFallThroughPending) {
                commands.add(QueueCommand.PublishSnapshot(snapshot()))
            }
            return commands
        }

        val gen = currentGeneration.get()

        // RepeatMode.ONE — restart current track under new generation. Law Q6.
        if (queueManager.snapshot().repeatMode == RepeatMode.ONE) {
            // Invariant uniformity — every gen-bump site clears the flag.
            // Currently dominated by the COMPLETED guard above, but a future guard
            // widening must not silently leak the flag into the new generation.
            _immediateCutPending = false
            val newGen = currentGeneration.incrementAndGet()
            cancelPrewarm(commands)
            _prewarmTriggered = false
            val track = queueManager.currentTrack()
            if (track != null) {
                // RepeatMode.ONE loop — feasibility UNKNOWN (same track, no pre-warm comparison)
                _lastCommitPath = TransitionCommitPath.COLD_START
                commands.add(QueueCommand.EmitTransitionEvent(TrackTransitionEvent(
                    fromTrack = track,
                    toTrack = track,
                    transitionType = _transitionPolicy,
                    feasibility = TransitionFeasibility.UNKNOWN,
                    commitPath = TransitionCommitPath.COLD_START,
                    generation = newGen,
                    timestampMs = System.currentTimeMillis(),
                )))
                commands.add(QueueCommand.StartTrack(track, null, newGen))
                _sessionActive = true
            }
            commands.add(QueueCommand.PublishSnapshot(snapshot()))
            return commands
        }

        val prewarm = _prewarmContext
        val fromTrack = queueManager.currentTrack()

        when {
            prewarm is PrewarmContext.Ready && prewarm.generation == gen -> {
                // Pre-warm ready at session termination — transport-cycle handoff.
                // Two entry paths land here:
                //   1. REGIME_BREAK feasibility — transport reconfiguration required
                //      (different sample rate / bit depth / format / etc.)
                //   2. SAME_RENDER_REGIME feasibility BUT structuralConfigStale=true —
                //      The running session's captured mode
                //      config (DVC state) diverged from live user intent, so
                //      handlePrewarmUpdated rejected the drain-swap even though
                //      the regime was reusable. The prewarmed payload is still
                //      valid and gets handed off via transport cycle.
                // Full transport cycle: StopSession already happened (session terminated).
                val toTrack = prewarm.request
                queueManager.advance()

                _lastCommitPath = TransitionCommitPath.TRANSPORT_CYCLE
                commands.add(QueueCommand.EmitTransitionEvent(TrackTransitionEvent(
                    fromTrack = fromTrack,
                    toTrack = toTrack,
                    transitionType = _transitionPolicy,
                    feasibility = prewarm.feasibility,
                    commitPath = TransitionCommitPath.TRANSPORT_CYCLE,
                    generation = gen,
                    timestampMs = System.currentTimeMillis(),
                )))

                // Non-DVC structural divergences pass digitalVolumeEnabled = null so
                // the engine reads live state at session assembly, honoring any toggle
                // that occurred between prewarm build and session rebuild. The prewarm's
                // captured snapshot is stale the moment the user touches a structural
                // toggle — we cannot trust it for session-config decisions. Engine's
                // `executeCreateSession` falls back to `digitalVolumeEnabledLive` when
                // the command carries null. DVC's specific path is now immediate-rebuild
                // (RestartCurrentAtPositionMs) and does not hit this
                // branch in steady state.
                commands.add(QueueCommand.StartTrack(
                    request = toTrack,
                    payload = prewarm.payload,
                    generation = gen,
                    prewarmSourceMetadata = prewarm.sourceMetadata,
                    prewarmIntegerDecoderPath = prewarm.decoderPath,
                    wideOutputTargetSnapshot = prewarm.wideOutputTargetSnapshot,
                    prewarmTargetFrames = prewarm.targetFrames,
                    prewarmFileDurationMs = prewarm.fileDurationMs,
                    prewarmResolvedMimeType = prewarm.resolvedMimeType,
                    digitalVolumeEnabled = null,  // live DV at session assembly
                ))
                _sessionActive = true
                _prewarmContext = PrewarmContext.Idle
                _prewarmTriggered = false
            }

            prewarm is PrewarmContext.Failed && prewarm.generation == gen -> {
                // Pre-warm failed but next track exists — cold start
                val nextTrack = queueManager.nextTrack()
                if (nextTrack != null) {
                    queueManager.advance()
                    // Feasibility UNKNOWN — pre-warm failed, no comparison available
                    _lastCommitPath = TransitionCommitPath.COLD_START
                    commands.add(QueueCommand.EmitTransitionEvent(TrackTransitionEvent(
                        fromTrack = fromTrack,
                        toTrack = nextTrack,
                        transitionType = _transitionPolicy,
                        feasibility = TransitionFeasibility.UNKNOWN,
                        commitPath = TransitionCommitPath.COLD_START,
                        generation = gen,
                        timestampMs = System.currentTimeMillis(),
                    )))
                    commands.add(QueueCommand.StartTrack(nextTrack, null, gen))
                    _sessionActive = true
                }
                _prewarmContext = PrewarmContext.Idle
                _prewarmTriggered = false
            }

            else -> {
                // No pre-warm ready, or stale generation — cold start fallback.
                // Bump generation and cancel any
                // in-flight prewarm BEFORE emitting StartTrack so a late PrewarmUpdated(Ready)
                // at the old generation cannot pass the generation guard and phantom-commit
                // a SwapSource. Mirrors the RepeatMode.ONE branch discipline (L885-902).
                // _immediateCutPending cleared per gen-bump-site invariant
                // uniformity (L885-902 note). SKIPPED-path trace: _immediateCutPending can be
                // true on SKIPPED only if a T14 ImmediateCutSwap raced with the engine's
                // SKIPPED emission — the early-return guard (L855) blocks only COMPLETED under
                // _immediateCutPending, not SKIPPED. Clearing _immediateCutPending here on
                // the SKIPPED→else path is correct: the bridge's in-flight T14 coroutine will
                // find a null session at commit time (session terminated) → FAIL_COLD_START,
                // which re-arms cleanly onto the new generation. No T14→StartTrack overlap.
                _immediateCutPending = false
                val newGen = currentGeneration.incrementAndGet()
                cancelPrewarm(commands)
                _prewarmTriggered = false
                val nextTrack = queueManager.nextTrack()
                if (nextTrack != null) {
                    queueManager.advance()
                    // Feasibility UNKNOWN — no pre-warm comparison available
                    _lastCommitPath = TransitionCommitPath.COLD_START
                    commands.add(QueueCommand.EmitTransitionEvent(TrackTransitionEvent(
                        fromTrack = fromTrack,
                        toTrack = nextTrack,
                        transitionType = _transitionPolicy,
                        feasibility = TransitionFeasibility.UNKNOWN,
                        commitPath = TransitionCommitPath.COLD_START,
                        generation = newGen,
                        timestampMs = System.currentTimeMillis(),
                    )))
                    commands.add(QueueCommand.StartTrack(nextTrack, null, newGen))
                    _sessionActive = true
                }
                _prewarmContext = PrewarmContext.Idle
            }
        }

        commands.add(QueueCommand.PublishSnapshot(snapshot()))
        return commands
    }

    private fun handlePacingUpdate(event: QueueEvent.PacingUpdate): List<QueueCommand> {
        // The crossfade label is derived from the live fact every tick (stale by at most one tick while the
        // session lives; a session's end withdraws it at once, in handleSessionTerminated); the snapshot is published on a
        // flip only, never every tick. Off Wide the span is -1, so this never flips.
        val deployed = event.framesEmitted - event.pipelineDepthFrames
        val sounding = event.passageMixEndFrames >= 0 && deployed >= event.passageMixStartFrames && deployed < event.passageMixEndFrames
        val wasSounding = _crossfadeSoundingGeneration == currentGeneration.get()
        _crossfadeSoundingGeneration = if (sounding) currentGeneration.get() else -1L
        val commands = pacingPrewarmCommands(event)
        if (sounding == wasSounding || commands.any { it is QueueCommand.PublishSnapshot }) return commands
        return commands + QueueCommand.PublishSnapshot(snapshot())
    }

    private fun pacingPrewarmCommands(event: QueueEvent.PacingUpdate): List<QueueCommand> {
        // §TR6(a) advances the queue pointer at the commit, so the next track is one past the pointer
        // and no in-flight count offsets it.
        // Threshold is selected per NEXT track's arm —
        // an HTTP(S) next track widens the window to the network budget
        // (PREWARM_THRESHOLD_NETWORK_MS, itemized at its declaration); local
        // keeps the tight 2s window. Peeked once here; queue shape does not
        // mutate within this handler, so the same peek serves the trigger arms.
        val nextTrackPeek = queueManager.peekTrack(1)
        val threshold =
            PrewarmController.prewarmThresholdMsFor(nextTrackPeek?.uriString) *
                event.outputSampleRateHz / 1000

        // Compute the live in-tail predicate — mirrors the two-phase
        // trigger exactly (§SC7 drain-phase / §SC13 emission-phase) so that _inPrewarmWindow is
        // provably equivalent to the conditions that would fire BeginPrewarm, and therefore
        // self-corrects on every pacing tick (including after a backward seek rebases framesEmitted).
        val drainPhase = event.emissionComplete && event.pipelineDepthFrames > 0
        val effectiveRemaining =
            if (drainPhase) event.pipelineDepthFrames
            else (event.targetFrames - event.framesEmitted) + event.pipelineDepthFrames
        val inTail = nextTrackPeek != null && effectiveRemaining <= threshold
        _inPrewarmWindow = inTail

        // The derived END. A queue session's decimator (every USB
        // session runs the reservoir) pipeline HOLDs at its track's end for a join ticket; the prewarm above (timed by audible remaining) stages it
        // when the reservoir has drained to the prewarm window. If the reservoir has drained to the DRAIN FLOOR and
        // still nothing is staged (no next track, a withdrawn or cancelled prewarm, a format or regime break, a build
        // that is late), no continuation will come in time: END the hold, early enough that the reservoir still sounds
        // A's owed tail. Derived live from the tick's facts every time, never latched; the bridge's declaration is
        // idempotent, and the flag drops once the hold has ended or a ticket is staged (it is staged primed: the prewarm
        // pre-read its first chunk). This is the TIMELY end: it fires while the reservoir still sounds,
        // and it is the end the plain-JVM rig drives through this coordinator. Its distinct partner is the
        // empty-reservoir backstop in PacedStreamingSession: cut-off insurance for the case where NO pacing tick reaches this
        // coordinator (the generation guard in SessionLifecycleManager), which declares the same verdict, late but whole.
        if (event.holdAwaitingVerdict && event.emissionComplete &&
            event.pipelineDepthFrames <= PrewarmController.HOLD_END_FLOOR_MS * event.outputSampleRateHz / 1000
        ) {
            return listOf(QueueCommand.EndHold)
        }

        // SR (stay-latch reset): when not-in-tail AND the prewarm latch is orphaned (context is
        // Idle — swap was staged and consumed, leaving _prewarmTriggered=true stuck), reset the
        // latch so prewarm re-arms naturally as playback re-approaches the new track end.
        // Emit QueueCommand.CancelPrewarm DIRECTLY (not the guarded cancelPrewarm() helper — the
        // helper no-ops when _prewarmContext is Idle, which is exactly this precondition, so it
        // would leave any in-flight IO job alive to re-stage and re-latch).
        // Guard: targetFrames==MAX_VALUE (T14/pinned) and pendingTransitionCount>0 (transition
        // already staging) are machinery windows where a reset would be incorrect.
        if (!inTail && _prewarmTriggered && _prewarmContext is PrewarmContext.Idle
            && event.targetFrames != Long.MAX_VALUE && !_immediateCutPending
            && event.pendingTransitionCount == 0
        ) {
            _prewarmTriggered = false
            return listOf(QueueCommand.CancelPrewarm, QueueCommand.PublishSnapshot(snapshot()))
        }

        if (_prewarmTriggered) return emptyList()

        // §SC7: During drain, depth IS remaining. Exact prewarm trigger.
        if (event.emissionComplete && event.pipelineDepthFrames > 0) {
            if (event.pipelineDepthFrames > threshold) return emptyList()
            val nextTrack = nextTrackPeek ?: return emptyList()
            if (_prewarmContext !is PrewarmContext.Idle) return emptyList()
            _prewarmTriggered = true
            return listOf(QueueCommand.BeginPrewarm(nextTrack, currentGeneration.get(), queueManager.trueNextEntryId()))
        }

        // §SC13: Emission phase — use audible remaining (emission + depth).
        // At shallow depth, audible ≈ emission. At deep reservoir, emission
        // runs far ahead of audible — depth closes the gap, deferring prewarm
        // to drain-phase where it fires at 2s before audible end.
        val audibleRemaining = (event.targetFrames - event.framesEmitted) + event.pipelineDepthFrames
        if (audibleRemaining > threshold) return emptyList()

        val nextTrack = nextTrackPeek ?: return emptyList()
        if (_prewarmContext !is PrewarmContext.Idle) return emptyList()
        _prewarmTriggered = true
        return listOf(QueueCommand.BeginPrewarm(nextTrack, currentGeneration.get(), queueManager.trueNextEntryId()))
    }

    /**
     * Append tracks to end of queue. No generation change, no epoch change: queue shape mutation only. Under shuffle
     * `addTrack` can place a track right after the current one, so an append can change the true next track; the
     * bridge's edit-time helper then withdraws the stale prewarm (the swap-locked withdrawal). This handler itself stays a pure queue mutation.
     */
    private fun handleAppendTracks(tracks: List<OneFilePlaybackRequest>): List<QueueCommand> {
        for (track in tracks) {
            queueManager.addTrack(track)
        }
        return listOf(QueueCommand.PublishSnapshot(snapshot()))
    }

    /** Insert tracks after current. No generation change, no epoch change: queue shape mutation only. It changes the
     *  true next track, so the bridge's edit-time helper withdraws the stale prewarm and staged swap
     *  (the swap-locked withdrawal); this handler stays a pure queue mutation. */
    private fun handleInsertAfterCurrent(tracks: List<OneFilePlaybackRequest>): List<QueueCommand> {
        queueManager.insertAfterCurrent(tracks)
        return listOf(QueueCommand.PublishSnapshot(snapshot()))
    }

    /** Jump to a specific track by raw index. Same pattern as handleSkipNext.
     *
     *  [pointerReturned]: the tap's `cancelSpeculation` has just returned the pointer
     *  from a committed track to the sounding one, and the session already plays the committed track's bytes after the
     *  sounding one's tail. The same-index short-circuit is then skipped, so a jump to the sounding track restarts it
     *  by the ordinary path below; a jump to any other index is unchanged.
     *
     *  [fromOverride] (from [handleWithdrawnCommitBoundary] only): the track the listener heard
     *  and saw, when the pointer does not name it. It becomes the transition's `fromTrack`, which the listening record
     *  (SanctumWriter) uses to close the outgoing track's play. Null: the pointer's current track, as before. */
    private fun handleJumpTo(
        rawIndex: Int,
        pointerReturned: Boolean = false,
        fromOverride: OneFilePlaybackRequest? = null,
    ): List<QueueCommand> {
        val commands = mutableListOf<QueueCommand>()

        // Short-circuit if already at this track and session is active
        val fromTrack = fromOverride ?: queueManager.currentTrack()
        if (!pointerReturned && rawIndex == queueManager.snapshot().currentIndex && fromTrack != null && _sessionActive) {
            commands.add(QueueCommand.PublishSnapshot(snapshot()))
            return commands
        }

        // User navigation intent — increment generation (Law S2)
        val gen = currentGeneration.incrementAndGet()
        cancelPrewarm(commands)
        _prewarmTriggered = false
        // Unconditional clear at gen-bump time.
        // T14 emission branch below re-sets to true when eligible.
        _immediateCutPending = false

        queueManager.jumpTo(rawIndex)
        val toTrack = queueManager.currentTrack()

        // queue.T14: if a session is active, attempt transport-continuous immediate cut.
        // Pointer is already at toTrack (queueManager.jumpTo above); bridge's commitImmediateCut
        // calls advanceTo(toTrack) which is idempotent. Bridge falls through to cold-start via
        // fallThroughToColdStart if any eligibility axis fails; the coordinator itself returns here.
        if (_sessionActive && toTrack != null) {
            emitImmediateCut(commands, fromTrack, toTrack, gen)
            return commands
        }

        if (_sessionActive) {
            commands.add(QueueCommand.StopSession)
            _sessionActive = false
        }

        if (toTrack != null) {
            _lastCommitPath = TransitionCommitPath.COLD_START
            commands.add(QueueCommand.EmitTransitionEvent(TrackTransitionEvent(
                fromTrack = fromTrack,
                toTrack = toTrack,
                transitionType = _transitionPolicy,
                feasibility = TransitionFeasibility.UNKNOWN,
                commitPath = TransitionCommitPath.COLD_START,
                generation = gen,
                timestampMs = System.currentTimeMillis(),
            )))
            commands.add(QueueCommand.StartTrack(toTrack, null, gen))
            _sessionActive = true
        }

        commands.add(QueueCommand.PublishSnapshot(snapshot()))
        return commands
    }

    /** Remove a track by raw index.
     *  Non-current: no generation change (queue shape mutation). If the removed track was the true next, the bridge's
     *  edit-time helper withdraws the prewarm and staged swap aimed at it (the swap-locked withdrawal); this branch stays a pure queue mutation.
     *  Current: generation increment, stop + restart at new current.
     *  A current removal with [continuous] (set by the bridge: outside a commit window,
     *  under the cut-over discriminator, on a queue that keeps a track) while a session is active cuts by T14
     *  ([emitImmediateCut]) from the removed track to the track the removal makes current, which is the target
     *  (the raw next, or the previous when the last was removed). `fromTrack` is read before the removal, no
     *  `StopSession`, the session stays active, and the snapshot is NOT published here: it is deferred to the cut (as
     *  [handlePlayQueue]'s continuous branch and [handleSkipNext]), the removal bumps [queueLoadEpoch], and the bridge's
     *  stale-rail guard drops index-addressed rail edits until the cut, or a fall-through, publishes. When
     *  the next track's prewarm is in flight at the tap, its cancel publishes early, exactly as on a skip. When the queue became empty it stops (`StopSession`) and publishes. Not continuous: the plain removal. */
    private fun handleRemoveTrack(rawIndex: Int, continuous: Boolean): List<QueueCommand> {
        val commands = mutableListOf<QueueCommand>()
        val isCurrent = rawIndex == queueManager.snapshot().currentIndex

        if (isCurrent) {
            val cutOver = continuous && _sessionActive
            val cutFrom = if (cutOver) queueManager.currentTrack() else null
            val gen = currentGeneration.incrementAndGet()
            cancelPrewarm(commands)
            _prewarmTriggered = false
            // Removing current track
            // invalidates any in-flight T14. The clear is unconditional; the continuous branch below
            // then issues its own cut through emitImmediateCut, which re-arms the flag.
            _immediateCutPending = false

            if (_sessionActive && !cutOver) {
                commands.add(QueueCommand.StopSession)
                _sessionActive = false
            }

            queueManager.removeTrack(rawIndex)

            if (cutOver) {
                queueLoadEpoch++  // The displayed queue is stale until the cut (or a fall-through) publishes.
                val cutTo = queueManager.currentTrack()
                if (cutTo != null && cutFrom != null) {
                    // Snapshot deferred to cut-time (bridge calls commitImmediateCut), as handleSkipNext.
                    emitImmediateCut(commands, cutFrom, cutTo, gen)
                    return commands
                }
                commands.add(QueueCommand.StopSession)
                _sessionActive = false
            }

            val newCurrent = queueManager.currentTrack()
            if (newCurrent != null) {
                _lastCommitPath = TransitionCommitPath.COLD_START
                commands.add(QueueCommand.StartTrack(newCurrent, null, gen))
                _sessionActive = true
            }
        } else {
            queueManager.removeTrack(rawIndex)
        }

        commands.add(QueueCommand.PublishSnapshot(snapshot()))
        return commands
    }

    /**
     * **MUST be called under `QueueEventBridge.queueLock`.**
     * The removal of the committed current track inside its commit window (the pointer names the committed track while
     * the outgoing one still sounds): the bridge, which owns the transition ledger, routes [QueueEvent.RemoveTrack] /
     * [QueueEvent.RemoveTrackByEntryId] here instead of [handleRemoveTrack] when it sees that window. The entry leaves
     * the queue shape now, and the pointer is placed as follows. [landOnEntryId] is either the removed track's successor
     * in play order (which the bridge read before the removal), so the pointer lands on the successor by id; or, when
     * there is no successor, the sounding entry's id, so the pointer lands on the sounding entry and the queue ends
     * after it ([landOnTrack] names the sounding track, used only when no id is held). An id that has left the queue
     * lands nowhere, with no fallback to identity or value equality, and the pointer stays where the removal left it.
     * The snapshot and Next then agree. The session is NOT touched, so the outgoing track finishes whole. No generation
     * change, no prewarm act: the bridge withdraws the committed transition at its audible boundary and raises
     * [QueueEvent.WithdrawnCommitBoundary] ([handleWithdrawnCommitBoundary]), whose generation bump retires anything
     * staged meanwhile.
     */
    fun removeCommittedCurrent(
        rawIndex: Int,
        landOnEntryId: Long?,
        landOnTrack: OneFilePlaybackRequest?,
    ): List<QueueCommand> {
        queueManager.removeTrack(rawIndex)
        if (landOnEntryId != null) {
            queueManager.advanceToEntryId(landOnEntryId)
        } else if (landOnTrack != null) {
            queueManager.advanceTo(landOnTrack)
        }
        return listOf(QueueCommand.PublishSnapshot(snapshot()))
    }

    /**
     * The audible boundary of a transition whose committed track was removed in its
     * commit window. Runs under `queueLock` (the bridge's dispatch) and first re-verifies [QueueEvent.WithdrawnCommitBoundary.expectedGeneration]:
     * a navigation that landed since the boundary owns the session, and this event then does nothing. Otherwise it
     * delegates; it adds no session act of its own:
     *  - a successor that is still queued: [handleJumpTo] to it, with the pointer-returned form (the session plays the
     *    removed track's bytes, so no short-circuit) and the outgoing track as the transition's `fromTrack`; the T14
     *    door, or its cold-start fall-through, carries the cut;
     *  - no successor: [handleStop], the queue ending after the outgoing track. The removed track's sounding moments
     *    stop, the generation moves, the pointer stays on the outgoing track, and nothing replays.
     */
    private fun handleWithdrawnCommitBoundary(event: QueueEvent.WithdrawnCommitBoundary): List<QueueCommand> {
        if (currentGeneration.get() != event.expectedGeneration) return emptyList()
        val successorIndex = event.successorEntryId?.let { queueManager.rawIndexOfEntryId(it) } ?: -1
        return if (successorIndex >= 0) {
            handleJumpTo(successorIndex, pointerReturned = true, fromOverride = event.fromTrack)
        } else {
            handleStop()
        }
    }

    /**
     * Move a track by display indices. No generation change — queue shape mutation only.
     *
     * The UI-disable gate ([PlaybackViewModel.queueReorderEnabled] = `!isPrewarmActive`)
     * blocks reorder while a prewarm is Building or Ready, closing the stale-prewarm race for any
     * NEW drag initiation. It does NOT cover a swap already staged (the controller is then
     * Idle, so the gate reads open) nor a drag already in flight when the window opens (the
     * library cannot abort an in-flight gesture). Both are cured
     * before the commit: this handler still carries no prewarm guard (it is pure: coordinate
     * translation + snapshot), but the bridge's edit-time helper, under the staged swap's lock,
     * cancels the prewarm and staged swap when the move changes the true next track. The
     * prefetch seam of a move made AFTER the commit is accepted.
     */
    private fun handleMoveTrack(fromDisplay: Int, toDisplay: Int): List<QueueCommand> {
        queueManager.moveDisplayEntry(fromDisplay, toDisplay)
        return listOf(QueueCommand.PublishSnapshot(snapshot()))
    }

    /**
     * Remove a track by stable entry id (identity-targeted). Resolves the id to a fresh
     * raw index against current queue state, then routes through [handleRemoveTrack] so
     * current-track removal keeps its full session/generation handling. A stale index
     * from a just-reordered tile cannot misfire here. No-op if the id is absent.
     *
     * [continuous] is carried through to [handleRemoveTrack].
     */
    private fun handleRemoveTrackByEntryId(entryId: Long, continuous: Boolean): List<QueueCommand> {
        val rawIndex = queueManager.rawIndexOfEntryId(entryId)
        return if (rawIndex >= 0) handleRemoveTrack(rawIndex, continuous) else emptyList()
    }

    private fun cancelPrewarm(commands: MutableList<QueueCommand>) {
        if (_prewarmContext !is PrewarmContext.Idle) {
            commands.add(QueueCommand.CancelPrewarm)
            _prewarmContext = PrewarmContext.Idle
        }
    }
}
