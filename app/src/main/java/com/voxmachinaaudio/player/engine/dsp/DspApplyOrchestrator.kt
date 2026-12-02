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

package com.voxmachinaaudio.player.engine.dsp

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch

/**
 * Single source of truth for the DSP "Apply Now" mechanic across all stages.
 *
 * **What it owns:**
 * - The dirty StateFlow per stage (one [MutableStateFlow] per registered stage)
 * - The visibility timeout per stage (one [Job] per registered stage, with
 *   the duration pinned by [StagePolicy.visibilityTimeoutMs])
 * - The visibility-timed-out StateFlow per stage (consumed by UI to hide
 *   the affordance after the timeout fires)
 * - The [applyNow] entry point that consumers tap to fire the seek-flush
 *
 * **What it does NOT own:**
 * - Session conditions (sessionActive, isReservoir, isBP, isDsd) — these
 *   are passed in at the [applyNow] call site as a [DspApplySessionConditions]
 *   snapshot. Subscribers to those flows live in the consumer (ViewModel /
 *   service), and they assemble the snapshot when calling.
 * - The seek-flush primitive itself — that lives in [ApplyNowSeekMath]
 *   for the math, and the orchestrator delegates to a caller-supplied
 *   `seekHandler` for the actual side effect.
 * - Stage-specific "in chain" predicates — supplied per-call by the consumer.
 *
 * **Why this shape:** the pure decision logic ([DspApplyDecisions]) is
 * fully testable as POJO functions. The orchestrator class is a thin
 * impure shell that wires it up to coroutines and the engine.
 *
 * **Construction:** the orchestrator takes a [CoroutineScope] (typically
 * the ViewModel's `viewModelScope` or a service-level scope) for the
 * timer jobs, and a `seekHandler: (outputDomainSeekTarget: Long) -> Unit`
 * for the actual seek-flush call. Stages are pre-registered via the
 * default policies in [DefaultStagePolicies]; further stages are added by
 * passing an extended map to the constructor.
 *
 * **Concurrency contract:** all dirty-state mutations happen via the
 * orchestrator's API (markDirty, markClean, applyNow). The visibility
 * timer cancels and restarts atomically per stage. Callers may invoke
 * the API from any thread; the underlying [MutableStateFlow] is
 * thread-safe and the timer launching uses [scope.launch].
 */
class DspApplyOrchestrator(
    private val scope: CoroutineScope,
    private val seekHandler: (outputDomainSeekTarget: Long) -> Unit,
    private val stagePolicies: Map<DspApplyStage, StagePolicy> = DefaultStagePolicies,
) {

    /** Per-stage dirty StateFlows. Created at init for every stage in [stagePolicies]. */
    private val dirtyFlows: Map<DspApplyStage, MutableStateFlow<Boolean>> =
        stagePolicies.keys.associateWith { MutableStateFlow(false) }

    /** Per-stage visibility-timed-out StateFlows. True after the timer fires. */
    private val timedOutFlows: Map<DspApplyStage, MutableStateFlow<Boolean>> =
        stagePolicies.keys.associateWith { MutableStateFlow(false) }

    /** Per-stage visibility timer jobs. Cancelled and restarted on each markDirty. */
    private val timerJobs: MutableMap<DspApplyStage, Job?> =
        stagePolicies.keys.associateWith { null as Job? }.toMutableMap()


    /**
     * Observable dirty StateFlow for a given stage. Consumers (UI) subscribe
     * to this to know whether to render the Apply Now affordance.
     *
     * @throws IllegalArgumentException if the stage was not registered at
     *   construction time.
     */
    fun dirtyFlow(stage: DspApplyStage): StateFlow<Boolean> =
        (dirtyFlows[stage]
            ?: throw IllegalArgumentException("Stage $stage not registered with orchestrator"))
            .asStateFlow()

    /**
     * Observable visibility-timed-out StateFlow. True iff the visibility
     * timer has fired since the last dirty change. The UI uses this to
     * hide the affordance after [StagePolicy.visibilityTimeoutMs] of
     * inactivity.
     */
    fun visibilityTimedOutFlow(stage: DspApplyStage): StateFlow<Boolean> =
        (timedOutFlows[stage]
            ?: throw IllegalArgumentException("Stage $stage not registered with orchestrator"))
            .asStateFlow()

    /**
     * Read the current dirty state of a stage without subscribing. Soft-read
     * accessor: returns `false` for unregistered stages instead of throwing
     * (deliberate asymmetry with [dirtyFlow] / [visibilityTimedOutFlow], which
     * throw because they are used by UI subscribers where a missing stage is
     * a programmer error). [isDirty] is used by [applyNow]'s short-circuit
     * check, where probing an unregistered stage should resolve to "not
     * dirty, no apply" rather than crashing the apply path.
     */
    fun isDirty(stage: DspApplyStage): Boolean =
        dirtyFlows[stage]?.value == true


    /**
     * Mark a stage dirty. Called by setting writers (e.g., when the user
     * adjusts an EQ band). Resets the visibility timeout if one is configured.
     *
     * Idempotent: marking an already-dirty stage dirty again still resets
     * the visibility timer (so the user has another full timeout window
     * to act on the new change).
     */
    fun markDirty(stage: DspApplyStage) {
        val flow = dirtyFlows[stage] ?: return
        flow.value = true
        timedOutFlows[stage]?.value = false
        startVisibilityTimer(stage)
    }

    /**
     * Mark a stage clean. Called by:
     * - The [applyNow] success path, after the seek-flush fires
     * - Session-rebuild paths (cold start, transport cycle), where the new
     *   session inherits the latest settings and dirty becomes meaningless
     *
     * Cancels the visibility timer.
     */
    fun markClean(stage: DspApplyStage) {
        val flow = dirtyFlows[stage] ?: return
        flow.value = false
        timedOutFlows[stage]?.value = false
        cancelVisibilityTimer(stage)
    }

    /** Mark every registered stage clean at once. Useful for session rebuilds. */
    fun markAllClean() {
        for (stage in dirtyFlows.keys) markClean(stage)
    }


    /**
     * Compute the blocked reason for a stage given a session-conditions
     * snapshot. Pure delegate to [DspApplyDecisions.computeBlockedReason]
     * with the stage's pre-registered policy applied.
     *
     * @param stage The stage to query.
     * @param session Session-level conditions snapshot.
     * @param inChain Stage-specific predicate: is this stage currently in
     *   the audio chain? See [DspApplyDecisions.computeBlockedReason] for
     *   the contract.
     */
    fun blockedReason(
        stage: DspApplyStage,
        session: DspApplySessionConditions,
        inChain: Boolean,
    ): BlockedReason? {
        val policy = stagePolicies[stage] ?: return null
        return DspApplyDecisions.computeBlockedReason(
            stagePolicy = policy,
            dirty = isDirty(stage),
            inChain = inChain,
            session = session,
        )
    }

    /**
     * Stage-aware blocked reason display text, or null if the stage is
     * unblocked. Resolves via [StagePolicy.displayTextFor] so each stage
     * can override the enum's default string for context-specific phrasing
     * (e.g. CONVOLVER overrides [BlockedReason.STAGE_NOT_IN_CHAIN] from
     * "Not active in current session" to "No convolver in audio chain").
     */
    fun blockedReasonText(
        stage: DspApplyStage,
        session: DspApplySessionConditions,
        inChain: Boolean,
    ): String? {
        val policy = stagePolicies[stage] ?: return null
        val reason = DspApplyDecisions.computeBlockedReason(
            stagePolicy = policy,
            dirty = isDirty(stage),
            inChain = inChain,
            session = session,
        ) ?: return null
        // The lock base is shared by Bit Perfect and the DSD Modulated creed; name the one holding it.
        if (reason == BlockedReason.BIT_PERFECT_MODE && session.lockedByCreed) {
            return CREED_LOCK_DISPLAY_TEXT
        }
        return policy.displayTextFor(reason)
    }

    /**
     * Compute the rendered button state for a stage. Pure delegate to
     * [DspApplyDecisions.computeButtonState] using the stage's display
     * mode and the current visibility-timed-out flag.
     */
    fun buttonState(
        stage: DspApplyStage,
        session: DspApplySessionConditions,
        inChain: Boolean,
    ): DspApplyDecisions.ButtonState {
        val policy = stagePolicies[stage] ?: return DspApplyDecisions.ButtonState.HIDDEN
        val reason = blockedReason(stage, session, inChain)
        return DspApplyDecisions.computeButtonState(
            dirty = isDirty(stage),
            reason = reason,
            displayMode = policy.displayMode,
            visibilityTimedOut = timedOutFlows[stage]?.value == true,
        )
    }

    /**
     * Fire the Apply Now seek-flush for a stage. Computes the seek target
     * via [ApplyNowSeekMath] using the stage's per-policy `rewindMs`,
     * delegates to [seekHandler] for the actual seek call, and marks the
     * stage clean on success.
     *
     * **Pre-conditions checked:**
     * 1. Stage is dirty (else returns [ApplyResult.NotDirty] without side effect)
     * 2. Stage's blocked-reason inventory is empty (else returns [ApplyResult.Blocked])
     *
     * **Side effects on success:**
     * 1. [seekHandler] is invoked with the output-domain seek target
     * 2. The stage's dirty flag is cleared
     * 3. The visibility timer is cancelled
     *
     * @param stage The stage to apply.
     * @param session Session-level conditions snapshot.
     * @param inChain Stage's "in chain" predicate.
     * @param currentTrackOutputFrames Current track-relative output position
     *   (typically `pacing.trackDeployedFrames`).
     * @param outputSampleRateHz Current session output rate (typically
     *   `activeSessionSpec.sampleRateHz`). Must be > 0.
     * @param rewindMsOverride This call's rewind window in place of the stage's constant, or null for the constant. The
     *   resampler stage passes [rewindMsFor]: the new kernel's tail added to the reservoir term.
     */
    fun applyNow(
        stage: DspApplyStage,
        session: DspApplySessionConditions,
        inChain: Boolean,
        currentTrackOutputFrames: Long,
        outputSampleRateHz: Int,
        rewindMsOverride: Long? = null,
    ): ApplyResult {
        if (!isDirty(stage)) return ApplyResult.NotDirty
        val reason = blockedReason(stage, session, inChain)
        if (reason != null) return ApplyResult.Blocked(reason)
        val policy = stagePolicies[stage] ?: return ApplyResult.NotDirty
        val seekTarget = ApplyNowSeekMath.computeRewindTargetFrames(
            currentTrackOutputFrames = currentTrackOutputFrames,
            outputSampleRateHz = outputSampleRateHz,
            rewindMs = rewindMsOverride ?: policy.rewindMs,
        )
        seekHandler(seekTarget)
        markClean(stage)
        return ApplyResult.Success
    }

    /**
     * The rewind for [stage] when the kernel the apply installs has a [kernelTailMs] (its group delay plus block
     * latency, from its description): the stage's constant, which is the reservoir term, plus that tail. The resampler
     * stage's 500 ms was "reservoir depth worst case + FIR tail" when the kernel's tail was a few milliseconds; the
     * cascade's is 62 ms (MATHEMATICAL) to 145 ms (BRICKWALL) at 44.1 kHz to 48 kHz, so the tail is added, not assumed.
     */
    fun rewindMsFor(stage: DspApplyStage, kernelTailMs: Long): Long =
        (stagePolicies[stage]?.rewindMs ?: 0L) + kernelTailMs.coerceAtLeast(0L)


    private fun startVisibilityTimer(stage: DspApplyStage) {
        val timeoutMs = stagePolicies[stage]?.visibilityTimeoutMs ?: return
        cancelVisibilityTimer(stage)
        timerJobs[stage] = scope.launch {
            delay(timeoutMs)
            timedOutFlows[stage]?.value = true
        }
    }

    private fun cancelVisibilityTimer(stage: DspApplyStage) {
        timerJobs[stage]?.cancel()
        timerJobs[stage] = null
    }
}
