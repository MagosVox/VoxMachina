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

package com.voxmachinaaudio.player.engine.focus

import com.voxmachinaaudio.player.common.FidelityPolicy
import com.voxmachinaaudio.player.common.refusesSoftwareVolume

/**
 * Actions the engine should take in response to audio focus changes.
 */
enum class AudioFocusAction {
    /** Resume playback (focus gained). */
    PLAY,
    /** Pause playback (permanent focus loss). */
    PAUSE,
    /**
     * Pause for a non-duckable transient focus loss (call, alarm).
     *
     * Distinct from [PAUSE] by provenance only: [PAUSE_FOR_CALL] originates from
     * [AudioManager.AUDIOFOCUS_LOSS_TRANSIENT] (non-duckable — call, alarm), while
     * [PAUSE] originates from [AudioManager.AUDIOFOCUS_LOSS] (permanent loss). Both
     * actions reach `p.pause()` in the handler and both arm [resumeOnFocusGain] when
     * the session was playing — the flag-arming behavior is IDENTICAL. The distinction
     * is solely for diagnostics and future provenance-sensitive logic.
     *
     * The two Android transient subtypes
     * ([AudioManager.AUDIOFOCUS_LOSS_TRANSIENT] and
     * [AudioManager.AUDIOFOCUS_LOSS_TRANSIENT_CAN_DUCK]) must never be collapsed.
     */
    PAUSE_FOR_CALL,
    /** Reduce volume via native gain (transient loss under WIDE/SOURCE_MATCHING, or BIT_PERFECT + DV ON). */
    DUCK,
    /** Restore volume after ducking (focus regained after transient loss). */
    UNDUCK,
    /** Signal truly unmodified. Duckable transient focus loss ignored (BIT_PERFECT + DV OFF, or a software-volume-refusing posture). */
    IGNORE,
}

/**
 * Pure Kotlin policy determining what action to take on audio focus changes.
 *
 * Ducking routes through native post-reservoir gain, bounded by in-flight depth.
 * BIT_PERFECT immunity gated by actual session purity (policy + DV state):
 * - BIT_PERFECT + DV OFF: IGNORE — signal is sacred; duckable transient does not modify output.
 * - BIT_PERFECT + DV ON: DUCK — Contained Heresy already broke the seal.
 * - MODULATED_DSD (any DV state — the posture refuses software volume, so DV is never effective): IGNORE.
 * - WIDE/SOURCE_MATCHING: DUCK always.
 * Permanent loss always pauses regardless of policy.
 *
 * **Non-duckable transient (call, alarm) → PAUSE on every path and every policy.**
 * The [duckable] axis is the gatekeeper: a non-duckable request cannot be honored by
 * ducking under any policy. Policy/DVC are consulted only for duckable transients on
 * the sacred path.
 *
 * **Fidelity-critical invariant:** [computeLinearGain][com.voxmachinaaudio.player.engine.gain.GainController.computeLinearGain]
 * applies `duckGainDb` unconditionally (not gated by dvcActive). Routing DUCK under
 * BIT_PERFECT + no-DVC, or under the creed (`MODULATED_DSD`, which refuses software volume
 * whatever the DVC state), would put −12 dB on the bitstream and silently break the posture.
 * The IGNORE return under BP+no-DVC and under the creed is the load-bearing guard, not merely
 * a UX choice.
 *
 * DVC remains the SOLE
 * heresy that breaks BIT_PERFECT's seal. Force DoP / Force DoP ceiling /
 * Force PCM are route overrides that only take effect under non-BP
 * policies — under BIT_PERFECT they are silently inactivated by the
 * classifier, so they cannot reach this policy gate. For BIT_PERFECT the
 * audio focus predicate is therefore DVC-only; the creed (`MODULATED_DSD`)
 * adds a second arm, [refusesSoftwareVolume], which ignores a duckable loss
 * whatever the DVC state.
 *
 * JVM-testable, no Android dependency (charter.§I.6).
 */
class AudioFocusPolicy {

    /**
     * Permanent focus loss (e.g. another media app takes indefinite focus).
     * Always pause, regardless of policy.
     */
    fun onFocusLost(@Suppress("UNUSED_PARAMETER") policy: FidelityPolicy): AudioFocusAction =
        AudioFocusAction.PAUSE

    /**
     * Transient focus loss.
     *
     * **Non-duckable ([duckable] = false) — call, alarm:**
     * Always [AudioFocusAction.PAUSE]. Universal across all policies and both paths.
     * A non-duckable request cannot be honored by ducking under any fidelity policy.
     *
     * **Duckable ([duckable] = true) — notification:**
     * Sacred path only (USB iso). Policy / DV govern the carve-out:
     * - BIT_PERFECT + DV off → [AudioFocusAction.IGNORE] — signal is sacred; duck would
     *   contaminate the bitstream (duckGainDb applied unconditionally in computeLinearGain).
     * - A software-volume-refusing posture ([refusesSoftwareVolume] — `MODULATED_DSD`) → [AudioFocusAction.IGNORE]
     *   regardless of [digitalVolumeActive]: software volume is disallowed under the posture, and
     *   a duck would put gain on the modulator's wire (decided by the predicate, never left to the
     *   default arm).
     * - BIT_PERFECT + DV on / WIDE / SOURCE_MATCHING → [AudioFocusAction.DUCK].
     * On the wayward path, the Android framework auto-ducks USAGE_MEDIA; our duck() is a
     * no-op there, so this method is not called from that fork.
     *
     * @param duckable true for [AudioManager.AUDIOFOCUS_LOSS_TRANSIENT_CAN_DUCK]
     *                 (notification); false for [AudioManager.AUDIOFOCUS_LOSS_TRANSIENT]
     *                 (call, alarm). Never inferred — caller must carry the framework classification.
     * @param policy the active [FidelityPolicy] for the current session (sacred path only).
     * @param digitalVolumeActive whether DVC is structurally engaged for the current session.
     */
    fun onFocusLostTransient(
        duckable: Boolean,
        policy: FidelityPolicy,
        digitalVolumeActive: Boolean,
    ): AudioFocusAction = when {
        !duckable -> AudioFocusAction.PAUSE
        policy.refusesSoftwareVolume() -> AudioFocusAction.IGNORE
        policy == FidelityPolicy.BIT_PERFECT && !digitalVolumeActive -> AudioFocusAction.IGNORE
        else -> AudioFocusAction.DUCK
    }

    /**
     * Focus regained after loss.
     *
     * Duck restoration is independent of resume: the handler always unducks first
     * (idempotent), then checks [resumeOnFocusGain] to decide whether to resume.
     * This method provides the policy signal for the resume decision only.
     *
     * - [resumeOnFocusGain] true → [AudioFocusAction.PLAY] (we paused-for-focus; resume).
     * - [resumeOnFocusGain] false → [AudioFocusAction.IGNORE] (user paused, or focus was
     *   IGNORE'd — no resume, no resync).
     *
     * Duck state does not feed this decision; unduck is unconditional on GAIN and is
     * executed by the handler before consulting this method.
     *
     * Note: this method is the canonical resume-decision surface for the handler
     * (called from [decideFocusAction] on the PLAY action path). It is also exercised
     * directly in [AudioFocusPolicyTest] as a spec surface.
     *
     * @param resumeOnFocusGain true iff we paused a *playing or preparing* session for a
     *        non-duckable transient or permanent focus loss (set by the handler; cleared on
     *        PLAY/PAUSE/session-end/Trigger-B).
     */
    fun onFocusRegained(resumeOnFocusGain: Boolean): AudioFocusAction =
        if (resumeOnFocusGain) AudioFocusAction.PLAY else AudioFocusAction.IGNORE

    /**
     * Note on [onFocusLost]: this method is a spec surface (Android-free, testable) and is
     * exercised in [AudioFocusPolicyTest]. The permanent-loss PAUSE behavior is encoded
     * directly in [decideFocusAction]'s PAUSE arm (same invariant: pause regardless of policy).
     *
     * Threading contract for `resumeOnFocusGain` at the service layer:
     * All writes to `PlaybackService.resumeOnFocusGain` execute on the MAIN thread, enforced
     * by `PlaybackService.setResumeOnFocusGain`. The `engine.onSessionEnded` lambda runs on
     * the IO thread (SessionLifecycleManager dispatcher) — it marshals the flag write to main
     * via `serviceScope` (pinned to [Dispatchers.Main]). The handler ([handleFocusAction]) and
     * focus callbacks already execute on main, so their writes are direct. No read of the flag
     * in the handler can interleave with a concurrent off-main write.
     */
}


/**
 * The complete effect set the handler should apply for one focus event.
 *
 * All fields are independent; the handler executes each non-false directive in order:
 * unduck → pause → duck → resume → fireHvcResync → write [nextResumeFlag].
 *
 * Produced by [decideFocusAction]; consumed by [PlaybackService.handleFocusAction].
 *
 * @param shouldUnduck true iff the handler must call `pipeline.unduck()`.
 * @param shouldPause  true iff the handler must call `pipeline.pause()`.
 * @param shouldDuck   true iff the handler must call `pipeline.duck()` (sacred path only,
 *                     fidelity guard respected upstream).
 * @param shouldResume true iff the handler must call `pipeline.resume()`.
 * @param nextResumeFlag the value to write to `resumeOnFocusGain` after side-effects.
 * @param fireHvcResync true iff the handler must dispatch `dispatchHvcResyncBody("focus-regain")`.
 */
data class FocusDecisionResult(
    val shouldUnduck: Boolean,
    val shouldPause: Boolean,
    val shouldDuck: Boolean,
    val shouldResume: Boolean,
    val nextResumeFlag: Boolean,
    val fireHvcResync: Boolean,
)

/**
 * Pure, Android-free decision function for [PlaybackService.handleFocusAction].
 *
 * Derives the complete [FocusDecisionResult] from the event inputs without touching
 * any Android API or service state. The handler calls this function, then executes
 * each directive against the live pipeline and updates `resumeOnFocusGain`.
 *
 * Placement invariant: PAUSE_FOR_CALL and PAUSE are owner-agnostic
 * (both paths). Only the duckable-transient DUCK/IGNORE decision consults [isUsbOwner]
 * and [policy]/[digitalVolumeActive].
 *
 * Fidelity-critical invariant: DUCK is never indicated when
 * [isUsbOwner]=true AND [policy]=BIT_PERFECT AND [digitalVolumeActive]=false, nor when
 * [isUsbOwner]=true AND [policy] refuses software volume (`MODULATED_DSD`, whatever
 * [digitalVolumeActive] says).
 * [AudioFocusPolicy.onFocusLostTransient] enforces this — it returns IGNORE, which
 * maps to no duck directive here.
 *
 * @param rawAction the [AudioFocusAction] emitted by the adapter.
 * @param isUsbOwner true iff the active output owner is the USB iso path (sacred path).
 *        False for the wayward (Heretical/Penitent) path. Models [OutputOwner.Usb]
 *        without importing the service type.
 * @param policy the active [FidelityPolicy] (consulted only for duckable transient on
 *        sacred path; ignored on wayward).
 * @param digitalVolumeActive whether DVC is structurally engaged (same caveat as [policy]).
 * @param wasPlaying true iff the session was in `TransportState.Playing` OR
 *        `TransportState.Preparing` at the observed snapshot (Preparing = intent to play). Snapshot taken BEFORE the
 *        event is dispatched (race-free).
 * @param currentResumeFlag the current value of `resumeOnFocusGain` before this event.
 * @param focusPolicy the [AudioFocusPolicy] instance (passed for DI / testability).
 */
fun decideFocusAction(
    rawAction: AudioFocusAction,
    isUsbOwner: Boolean,
    policy: FidelityPolicy,
    digitalVolumeActive: Boolean,
    wasPlaying: Boolean,
    currentResumeFlag: Boolean,
    focusPolicy: AudioFocusPolicy,
): FocusDecisionResult = when (rawAction) {
    AudioFocusAction.PAUSE_FOR_CALL -> {
        // Non-duckable transient — owner-agnostic; unduck before pause.
        // Set resumeOnFocusGain only if session WAS playing.
        FocusDecisionResult(
            shouldUnduck = true,
            shouldPause = true,
            shouldDuck = false,
            shouldResume = false,
            nextResumeFlag = wasPlaying,
            fireHvcResync = false,
        )
    }

    AudioFocusAction.PAUSE -> {
        // Permanent loss — owner-agnostic; converges with PAUSE_FOR_CALL path.
        // Keep focus (do NOT abandon). Set flag only if session was playing.
        FocusDecisionResult(
            shouldUnduck = true,
            shouldPause = true,
            shouldDuck = false,
            shouldResume = false,
            nextResumeFlag = wasPlaying,
            fireHvcResync = false,
        )
    }

    AudioFocusAction.DUCK -> {
        // Duckable transient — sacred path only. Wayward: no action (framework auto-ducks).
        // Policy/DVC consulted only when [isUsbOwner]. Never sets resumeOnFocusGain.
        val duck = if (isUsbOwner) {
            focusPolicy.onFocusLostTransient(
                duckable = true,
                policy = policy,
                digitalVolumeActive = digitalVolumeActive,
            ) == AudioFocusAction.DUCK
        } else {
            false  // wayward: framework auto-ducks; our duck() is a no-op
        }
        FocusDecisionResult(
            shouldUnduck = false,
            shouldPause = false,
            shouldDuck = duck,
            shouldResume = false,
            nextResumeFlag = currentResumeFlag,  // unchanged
            fireHvcResync = false,
        )
    }

    AudioFocusAction.PLAY -> {
        // AUDIOFOCUS_GAIN. Always unduck (idempotent). Resume only if flag is set.
        val resume = focusPolicy.onFocusRegained(currentResumeFlag) == AudioFocusAction.PLAY
        FocusDecisionResult(
            shouldUnduck = true,
            shouldPause = false,
            shouldDuck = false,
            shouldResume = resume,
            nextResumeFlag = false,  // always cleared on GAIN
            fireHvcResync = resume,  // HVC resync only when we actually resume
        )
    }

    AudioFocusAction.UNDUCK -> {
        // Unreachable in production: the adapter ([AudioFocusAdapter]) never emits UNDUCK
        // directly — unduck is always the first step of the GAIN (PLAY) path, handled
        // unconditionally there. Retained for exhaustiveness on the sealed when-branch.
        FocusDecisionResult(
            shouldUnduck = true,
            shouldPause = false,
            shouldDuck = false,
            shouldResume = false,
            nextResumeFlag = currentResumeFlag,
            fireHvcResync = false,
        )
    }

    AudioFocusAction.IGNORE -> {
        // Unreachable in production: the adapter ([AudioFocusAdapter]) never emits IGNORE —
        // the BIT_PERFECT+no-DVC and creed (MODULATED_DSD) IGNORE decisions are made inside
        // [AudioFocusPolicy.onFocusLostTransient] and surface as shouldDuck=false (not as a raw
        // IGNORE action). Retained for exhaustiveness; the safe no-op result is correct in the impossible event it is reached.
        FocusDecisionResult(
            shouldUnduck = false,
            shouldPause = false,
            shouldDuck = false,
            shouldResume = false,
            nextResumeFlag = currentResumeFlag,
            fireHvcResync = false,
        )
    }
}
