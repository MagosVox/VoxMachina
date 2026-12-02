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

import com.voxmachinaaudio.player.audio.source.BufferedSourcePipeline
import com.voxmachinaaudio.player.engine.regime.TransportRegime
import com.voxmachinaaudio.player.engine.session.SessionPayload
import com.voxmachinaaudio.player.engine.workflow.OneFilePlaybackRequest
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.util.concurrent.atomic.AtomicLong

/**
 * Manages the pre-warm lifecycle for the next track.
 *
 * All async steps check generation at every commit boundary.
 * Stale work self-cancels and releases resources cleanly.
 * Sub-charter Laws G1, G2, P1-P6. Law TR3.
 *
 * Feasibility computed from [TransportRegime] data class equality (Law TR1).
 * Pre-warm is pipeline-only — no transport acquired. Sub-charter Law L3.
 *
 * @param pipelineBuilder Injectable factory for pipeline construction. Allows
 *   pure JVM testing with fakes — no Android dependencies.
 * @param currentGeneration Shared generation token. Owned by the coordinator.
 */
class PrewarmController(
    private val pipelineBuilder: PipelineBuilder,
    private val currentGeneration: AtomicLong,
) {
    /**
     * Abstraction for pipeline construction. Real implementation delegates
     * to [PlaybackSourceResolver]. Test fakes return controlled results.
     */
    fun interface PipelineBuilder {
        /**
         * Build a pipeline for the given request.
         *
         * @param openGuard the OWNING prewarm launch's supersession hook for
         *   blocking network opens
         *   — threaded by parameter end-to-end so the builder never reads a
         *   shared lane field a supersede may have reassigned. Null in
         *   local-only / test contexts.
         * `suspend`: the real builder awaits the
         * HTTP-aware DSD header witness, which reads the calling coroutine's own Job for
         * cancellation. Never bridge it with `runBlocking`.
         *
         * @return Pipeline and render metadata for feasibility computation.
         * @throws Exception on build failure.
         */
        suspend fun build(
            request: OneFilePlaybackRequest,
            openGuard: com.voxmachinaaudio.player.network.stream.NetworkOpenGuard?,
        ): PipelineBuildResult
    }

    data class PipelineBuildResult(
        val payload: SessionPayload,
        /** The transport regime the next track would require. Law TR1.
         *  Null = unknown or rejected under current policy — forces REGIME_BREAK. */
        val regime: TransportRegime?,
        /** Prewarm orchestrator build-time truth — "the soul."
         *  Populated by buildPipelineForPrewarm. Carried through PrewarmContext.Ready →
         *  QueueCommand.StartTrack → executeCreateSession. Without these, the engine
         *  creates a phantom session with wrong spec and zero frames. */
        val sourceMetadata: com.voxmachinaaudio.player.audio.diagnostics.SourceMetadata? = null,
        val targetFrames: Long = 0,
        val fileDurationMs: Long? = null,
        val resolvedMimeType: String? = null,
        /** DV truth snapshot captured at prewarm build time. Flows through to session creation. */
        val digitalVolumeEnabled: Boolean = false,
        /**
         * The decoder
         * that ACTUALLY produced the prewarmed integer-bypass bytes when [payload] is a
         * [SessionPayload.IntegerPayload] built over HTTP(S); `null` for float payloads,
         * local-file integer payloads (whose [sourceMetadata]`.decoderPath` is already
         * correct), and DSD payloads.
         *
         * **Full reach (three consuming arms, not one):**
         * - **Cold-start adoption:** carried through [PrewarmContext.Ready] →
         *   `QueueCommand.StartTrack.prewarmIntegerDecoderPath` →
         *   `QueueEventBridge.prewarmIntegerDecoderPath` → consumed by
         *   `SessionCreationDispatcher.tryBuildIntegerSessionFromPrewarm` at adoption —
         *   see that function's KDoc for why [sourceMetadata]`.decoderPath` alone is not
         *   sufficient on the HTTP libFLAC-first/ffmpeg-fallback arm.
         * - **T14 ImmediateCutSwap:** captured as `builtIntegerDecoderPath` immediately
         *   after `tryBuildIntegerPipelineForPrewarm` returns (same build call this
         *   field is populated from) and threaded into this same
         *   [PipelineBuildResult.decoderPath] field; consumed by
         *   `QueueEventBridge`'s own `reconcileIntegerDecoderLabel` helper before the
         *   T14 publish sites (`diagnosticsPublisher.updateSourceMetadata` and the
         *   `prewarmSourceMetadata` field write) ever see [sourceMetadata].
         * - **Drain-swap (§TR6):** threaded from [PrewarmContext.Ready]`.decoderPath` →
         *   `QueueCommand.SwapSource.decoderPath` (`PlaybackQueueCoordinator`'s
         *   `SwapSource` construction) → `QueueEventBridge`'s
         *   `PendingTransition.decoderPath` → reconciled against
         *   `PendingTransition.sourceMetadata` at `applyBoundaryTransition`, the
         *   audible-boundary instant the label becomes user-visible.
         */
        val decoderPath: com.voxmachinaaudio.player.audio.diagnostics.DecoderPath? = null,
        val wideOutputTargetSnapshot: com.voxmachinaaudio.player.common.WideOutputTarget? = null,
    )

    private val _context = MutableStateFlow<PrewarmContext>(PrewarmContext.Idle)

    /** Observable pre-warm lifecycle state. */
    val context: StateFlow<PrewarmContext> = _context.asStateFlow()

    private val _isPrewarmActive = MutableStateFlow(false)
    /** True when a pre-warm is in progress (Building or Ready).
     *  Used to disable fidelity policy changes during the prewarm window,
     *  preventing regime assumptions from being invalidated mid-build.
     *  §T11 / Law T4. */
    val isPrewarmActive: StateFlow<Boolean> = _isPrewarmActive.asStateFlow()

    /** Generation of the currently Ready payload (or -1 if not Ready).
     *  Used for generation-aware consume on stale exits — a newer prewarm must survive. */
    val activeGeneration: Long
        get() = (_context.value as? PrewarmContext.Ready)?.generation ?: -1L

    /**
     * Begin pre-warm for [request] under [capturedGeneration].
     *
     * Cancels any in-flight pre-warm. Each step validates generation
     * immediately before committing. Law G1.
     *
     * `suspend`: runs on the caller's coroutine
     * (the coordinator calls it from a coroutine on Dispatchers.IO) and suspends only
     * inside [PipelineBuilder.build]. A cancellation of that coroutine propagates out of
     * this method as [kotlinx.coroutines.CancellationException] - it is never mapped to
     * [PrewarmContext.Failed]. On cancellation the context is left at [PrewarmContext.Building];
     * the caller's [cancel] (or the next [beginPrewarm], whose cancelInternal resets it)
     * returns it to Idle.
     */
    suspend fun beginPrewarm(
        request: OneFilePlaybackRequest,
        capturedGeneration: Long,
        currentRegime: TransportRegime,
        currentSourceRateHz: Int = 0,
        // The launching lane's open
        // guard, forwarded verbatim to [PipelineBuilder.build] so the builder's
        // network opens register on the OWNING launch's guard.
        openGuard: com.voxmachinaaudio.player.network.stream.NetworkOpenGuard? = null,
        // The queue entry [request] was begun for, carried onto every context this
        // prewarm publishes so the coordinator can drop a late result whose target is no longer the true next track.
        targetEntryId: Long? = null,
    ) {
        // Cancel any existing pre-warm
        cancelInternal()

        // Step 1 — commit boundary: check generation before starting
        if (!isGenerationCurrent(capturedGeneration)) return

        // Publish Building state
        setContext(PrewarmContext.Building(request, capturedGeneration, targetEntryId))

        // Step 2 — commit boundary: check before pipeline construction
        if (!isGenerationCurrent(capturedGeneration)) {
            setContext(PrewarmContext.Idle)
            return
        }

        // Step 3 — pipeline construction
        val buildResult: PipelineBuildResult
        try {
            buildResult = pipelineBuilder.build(request, openGuard)
        } catch (e: Exception) {
            // A cancelled prewarm is not a failed one: let the cancellation propagate.
            if (e is kotlinx.coroutines.CancellationException) throw e
            // Step 3 failure — check generation before publishing Failed
            if (!isGenerationCurrent(capturedGeneration)) {
                setContext(PrewarmContext.Idle)
                return
            }
            setContext(PrewarmContext.Failed(
                request = request,
                reason = e.message ?: "Pipeline construction failed",
                generation = capturedGeneration,
                targetEntryId = targetEntryId,
            ))
            return
        }

        // Step 4 — commit boundary: check after pipeline built, before using it
        if (!isGenerationCurrent(capturedGeneration)) {
            releasePayload(buildResult.payload)
            setContext(PrewarmContext.Idle)
            return
        }

        // Step 5 — TransitionFeasibility computation. Laws TR1, R1, R2, P5.
        val nextSourceRate = buildResult.sourceMetadata?.sampleRateHz ?: 0
        val feasibility = computeFeasibility(
            currentRegime, buildResult.regime,
            currentSourceRateHz = currentSourceRateHz,
            nextSourceRateHz = nextSourceRate,
        )
        android.util.Log.i("PrewarmController", "Feasibility=$feasibility current=$currentRegime next=${buildResult.regime} sourceRate=$currentSourceRateHz→$nextSourceRate")

        // Step 5 — commit boundary: check after feasibility computed
        if (!isGenerationCurrent(capturedGeneration)) {
            releasePayload(buildResult.payload)
            setContext(PrewarmContext.Idle)
            return
        }

        // Step 6 — final commit: check generation one last time before Ready
        if (!isGenerationCurrent(capturedGeneration)) {
            releasePayload(buildResult.payload)
            setContext(PrewarmContext.Idle)
            return
        }

        setContext(PrewarmContext.Ready(
            request = request,
            payload = buildResult.payload,
            regime = buildResult.regime,
            feasibility = feasibility,
            generation = capturedGeneration,
            sourceMetadata = buildResult.sourceMetadata,
            targetFrames = buildResult.targetFrames,
            fileDurationMs = buildResult.fileDurationMs,
            resolvedMimeType = buildResult.resolvedMimeType,
            digitalVolumeEnabled = buildResult.digitalVolumeEnabled,
            decoderPath = buildResult.decoderPath,
            wideOutputTargetSnapshot = buildResult.wideOutputTargetSnapshot,
            targetEntryId = targetEntryId,
        ))
    }

    /** Cancel active pre-warm. Releases pipeline if Ready. */
    fun cancel() {
        cancelInternal()
    }

    /**
     * Cancel the attempt [captured] (a context read under the bridge's queueLock when an
     * edit withdrew it) only while it is still the controller's current context. A re-fire that has since replaced it
     * is a newer attempt and is left alone.
     */
    fun cancelIfCurrent(captured: PrewarmContext?) {
        if (captured == null || captured === PrewarmContext.Idle) return
        if (_context.value === captured) cancelInternal()
    }

    /**
     * Acknowledge that the engine has adopted the prewarmed pipeline.
     * Resets controller state to Idle **without** releasing the pipeline,
     * because ownership has already transferred to the active session.
     *
     * Must be called AFTER the engine has taken the pipeline reference
     * from the StartTrack command. Calling before transfer would leak
     * the controller's Ready state; calling cancel() instead would
     * destroy the live pipeline.
     */
    fun consume() {
        setContext(PrewarmContext.Idle)
    }

    private fun cancelInternal() {
        val current = _context.value
        if (current is PrewarmContext.Ready) {
            releasePayload(current.payload)
        }
        setContext(PrewarmContext.Idle)
    }

    /** Publish context and update the derived active flag atomically. */
    private fun setContext(ctx: PrewarmContext) {
        _context.value = ctx
        _isPrewarmActive.value = ctx is PrewarmContext.Building || ctx is PrewarmContext.Ready
    }

    private fun isGenerationCurrent(capturedGeneration: Long): Boolean =
        currentGeneration.get() == capturedGeneration

    private fun releasePayload(payload: SessionPayload) {
        when (payload) {
            is SessionPayload.ProducerPayload -> {
                // stopAndJoin ensures producer thread exits before
                // source is closed. requestStop() alone lets the producer race with
                // close(), causing read-after-close in native decoders.
                when (payload) {
                    is SessionPayload.FloatPayload -> {
                        payload.pipeline.stopAndJoin(500)
                        payload.pipeline.source.close()
                    }
                    is SessionPayload.IntegerPayload -> {
                        payload.pipeline.stopAndJoin(500)
                        payload.pipeline.source.close()
                    }
                    is SessionPayload.DsdPcmFloatPayload -> {
                        payload.pipeline.stopAndJoin(500)
                        payload.pipeline.source.close()
                    }
                }
            }
            is SessionPayload.StreamPayload -> {
                payload.close()
            }
            // The reader owns the decoder and the modulating unit;
            // closing it releases both (its close protocol is idempotent and safe against a call in flight).
            is SessionPayload.ModulatedPayload -> {
                payload.close()
            }
            // The join form is a canonicalised byte reader and nothing else (no
            // thread, no ring); releasing it closes the reader. Idempotent, and a no-op beneath a crossed reader.
            is SessionPayload.DsdJoinPayload -> {
                payload.close()
            }
        }
    }

    companion object {
        /**
         * Pre-warm begins when remaining frames fall below this threshold.
         *
         * Must exceed worst-case pipeline construction time in frames:
         *   probe latency:          ~100ms → 4800 frames at 48kHz
         *   admission evaluation:   ~1ms   → negligible
         *   pipeline construction:  ~50ms  → 2400 frames
         *   producer startup:       ~10ms  → 480 frames
         *   ring buffer fill:       ~200ms → 9600 frames (2s buffer at 48kHz)
         *   safety margin:          ~500ms → 24000 frames
         *
         * Total worst-case: ~861ms → ~41328 frames
         * Threshold = 2 seconds. Provides ~1 second of margin above worst-case.
         * Expressed as time, derived to frames at point of use with the session's
         * actual output rate. Never hardcoded as a frame count.
         *
         * Sub-charter Law P4.
         */
        const val PREWARM_THRESHOLD_MS = 2000L

        /**
         * The drain floor of a held decimator pipeline: on
         * every USB queue session (all run the native reservoir) the producer HOLDs at the end of its track awaiting a join ticket, and when the reservoir
         * has drained to this much audible audio with none staged, the coordinator derives the END verdict
         * ([QueueCommand.EndHold]) so that A's owed tail (the filter's flush) is still emitted while the reservoir sounds.
         *
         * Lower bound, the time from the tick that sees the floor to A's tail reaching the reservoir (worst case):
         *   snapshot cadence (the pacing tick is the snapshot's, 100 ms)       ~100ms
         *   command dispatch and execution on the engine                        ~50ms
         *   producer hold poll (HOLD_POLL_NANOS = 10 ms)                        ~10ms
         *   drain-wait derived wake (parks 10 ms while held)                    ~10ms
         *   re-entry into emission, flush read, chunk assembly, sink write      ~20ms
         *   Total ~190 ms; the floor is three times that: 600 ms.
         *
         * Upper bound, the prewarm window the join is staged in: the drain-phase prewarm fires at
         * [PREWARM_THRESHOLD_MS] (2000 ms, local next track) and its local worst-case build is ~861 ms
         * ([PREWARM_THRESHOLD_MS]), so a join is staged by ~1139 ms of depth; the floor (600 ms) sits below it, leaving
         * the build its whole worst case. A slower build (an HTTP next track: [PREWARM_THRESHOLD_NETWORK_MS]) that lands
         * after the floor is refused at stage time and builds the legacy handle (the pre-join behaviour, never a cold start).
         *
         * The HTTP band: an HTTP next track's prewarm fires at [PREWARM_THRESHOLD_NETWORK_MS] (8000 ms) and its itemized
         * worst case is ~7000 ms of build plus a ~1000 ms safety margin, so a join is staged by ~1000 ms of depth when the
         * build keeps to its itemization. A build that eats into the margin, 7400 ms or more (8000 - 600), lands after
         * the floor: the END wins, the late stage is refused and the legacy handle is built. A late join that falls to
         * legacy costs up to about 1 s (the legacy build's own ring fill) before B sounds, where a join would have been
         * gapless. A is never cut. This is the price of the timely end.
         *
         * This is the TIMELY end; the session's Phase 2 empty-reservoir backstop is the cut-off insurance for when no
         * pacing tick reaches the coordinator (the generation guard in SessionLifecycleManager), and fires only at an
         * empty reservoir.
         */
        const val HOLD_END_FLOOR_MS = 600L

        /**
         * Pre-warm threshold for a NEXT track sourced over HTTP(S).
         *
         * The 2s local budget was itemized from local worst-case (~861ms, above)
         * and never accounted for the network open. HTTP worst-case adds:
         *   connect timeout:        5000ms (NetworkInputStream connect budget)
         *   probe over HTTP:        ~1000ms (header fetch + MediaExtractor/FFmpeg probe)
         *   ring buffer fill:       ~1000ms (2s buffer at server-paced delivery)
         *   safety margin:          ~1000ms
         * Total worst-case: ~8000ms. Below this, every slow-server advance
         * silently degrades to a cold start (audible gap) because the prewarm
         * window closes before the pipeline reports ready.
         *
         * Selected per NEXT track at the trigger site
         * (`PlaybackQueueCoordinator.handlePacingUpdate`) via [prewarmThresholdMsFor] —
         * a local next track keeps the tight 2s window (no behavior change).
         */
        const val PREWARM_THRESHOLD_NETWORK_MS = 8000L

        /**
         * Producer readyLatch await budget for a LOCAL prewarm build, seconds.
         * Matches the historical hardcoded `await(2, SECONDS)`.
         */
        const val PREWARM_READY_LATCH_LOCAL_SECONDS = 2L

        /**
         * Producer readyLatch await budget for an HTTP(S) prewarm build, seconds.
         * Same 8s itemization as [PREWARM_THRESHOLD_NETWORK_MS]: the producer's
         * first ring-fill read blocks on the network open (5s connect ceiling)
         * plus server-paced fill. A 2s latch against that budget guarantees the
         * prewarm aborts (falls back to cold start) on any real-world server.
         */
        const val PREWARM_READY_LATCH_NETWORK_SECONDS = 8L

        /**
         * True when [uriString] names an HTTP(S) source. Mirrors the established
         * `isHttpUri` predicate idiom (QueueEventBridge / SessionCreationDispatcher).
         */
        fun isHttpUri(uriString: String?): Boolean =
            uriString != null &&
                (uriString.startsWith("http://", ignoreCase = true) ||
                    uriString.startsWith("https://", ignoreCase = true))

        /**
         * Per-arm prewarm threshold selection.
         * One branch: HTTP(S) next track → [PREWARM_THRESHOLD_NETWORK_MS];
         * anything else (local file, SAF, null) → [PREWARM_THRESHOLD_MS].
         */
        fun prewarmThresholdMsFor(uriString: String?): Long =
            if (isHttpUri(uriString)) PREWARM_THRESHOLD_NETWORK_MS else PREWARM_THRESHOLD_MS

        /**
         * Per-arm producer readyLatch budget selection.
         */
        fun prewarmReadyLatchSecondsFor(uriString: String?): Long =
            if (isHttpUri(uriString)) PREWARM_READY_LATCH_NETWORK_SECONDS
            else PREWARM_READY_LATCH_LOCAL_SECONDS

        /**
         * Compute transition feasibility by comparing transport regime identity.
         *
         * Two regimes are equal iff all fields match — Kotlin data class
         * structural equality.
         *
         * §TR6(d): cross-rate same-regime drain-swaps are now permitted. The
         * resampler ratio is corrected at drain-swap commit time by calling
         * [HotSwappableResamplerSource.reconfigure] inside [onSwapCommitted]
         * (before the callback returns). Post-resampler DSP processors are not touched —
         * they remain calibrated to the session's spec rate, which is invariant within
         * a same-regime cohort.
         *
         * Law TR1, sub-charter Laws R1, R2.
         *
         * @param currentSourceRateHz Retained for call-site compatibility. Inert
         *   post-§TR6(d) — the parameter is unused in feasibility computation.
         * @param nextSourceRateHz Retained for call-site compatibility. Inert
         *   post-§TR6(d) — the parameter is unused in feasibility computation.
         */
        fun computeFeasibility(
            current: TransportRegime,
            next: TransportRegime?,
            currentSourceRateHz: Int = 0,
            nextSourceRateHz: Int = 0,
        ): TransitionFeasibility = when {
            next == null -> TransitionFeasibility.REGIME_BREAK
            current != next -> TransitionFeasibility.REGIME_BREAK
            else -> TransitionFeasibility.SAME_RENDER_REGIME
        }
    }
}
