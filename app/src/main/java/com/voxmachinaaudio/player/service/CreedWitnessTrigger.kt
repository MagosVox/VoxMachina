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

package com.voxmachinaaudio.player.service

import com.voxmachinaaudio.player.audio.dsd.DsdCapabilityScanner
import com.voxmachinaaudio.player.common.CreedConsumedCause
import com.voxmachinaaudio.player.common.FidelityPolicy
import com.voxmachinaaudio.player.engine.FidelityPolicyRefusal
import com.voxmachinaaudio.player.engine.fidelityPolicyRefusalFor
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/**
 * What a witnessed DAC profile obliges the creed to do  - the PURE
 * verdict of [decideWitness].
 */
internal sealed interface WitnessDecision {
    /** Nothing is owed: no creed waits or is current, or the DAC can carry it. */
    data object NoChange : WitnessDecision

    /** The stored creed was waiting and the DAC can carry it: apply it, unpersisted (effect at the next track). */
    data class ApplyPending(val policy: FidelityPolicy) : WitnessDecision

    /**
     * The creed cannot be carried by this DAC: rewrite the store to Bit Perfect and announce it, once. [cause]
     * is what THIS profile showed (coda C1): it travels with the rewrite and is persisted beside the notice flag.
     */
    data class Consume(val cause: CreedConsumedCause) : WitnessDecision

    /**
     * The creed is refused ONLY because the witnessed DAC's rates were never read
     * ([FidelityPolicyRefusal.DAC_RATES_UNREAD]): nothing is consumed and nothing is
     * persisted, so the stored creed survives for the next attach whose rates are read. [waiting] is the creed's own
     * value, carried (the stored policy as a value, never a policy literal: the census of
     * `ShapedBitPinsTest` counts the creed by name, and this verdict adds no creed literal of its own).
     * [standIn] is true when the creed is CURRENT (selected, nothing pending): Bit Perfect then stands in,
     * unpersisted, with no notice flag and no cause, and the creed becomes [CreedWitnessTrigger.pending] (the
     * cold-start shape). False when the creed is already pending: there is nothing to apply and it keeps waiting.
     */
    data class Hold(val waiting: FidelityPolicy, val standIn: Boolean) : WitnessDecision
}

/**
 * The pure witness verdict. [pending] is the stored creed waiting for its first witnessed DAC (or null),
 * [selected] the service's selected policy NOW; the caller supplies BOTH from inside the lock the apply
 * runs under, so the verdict can never be stale. The verdict keys on the engine's own admission
 * predicate ([fidelityPolicyRefusalFor]) - never a re-spelling of it: admitted applies a pending creed, a refusal for
 * want of a native DSD alternate consumes it, and a refusal for want of READ rates holds it ([WitnessDecision.Hold]).
 */
internal fun decideWitness(
    pending: FidelityPolicy?,
    profile: DsdCapabilityScanner.DacDsdProfile?,
    selected: FidelityPolicy,
): WitnessDecision {
    if (profile == null) return WitnessDecision.NoChange
    if (pending == null && selected != FidelityPolicy.MODULATED_DSD) return WitnessDecision.NoChange
    return when (fidelityPolicyRefusalFor(FidelityPolicy.MODULATED_DSD, profile)) {
        FidelityPolicyRefusal.NO_WITNESSED_NATIVE_DSD_ALT -> WitnessDecision.Consume(consumedCauseOf(profile))
        // pending == null here means the creed is the CURRENT policy (the guard above), so `selected` IS the creed.
        FidelityPolicyRefusal.DAC_RATES_UNREAD -> WitnessDecision.Hold(waiting = pending ?: selected, standIn = pending == null)
        null -> if (pending != null) WitnessDecision.ApplyPending(pending) else WitnessDecision.NoChange
    }
}

/**
 * The cause the witnessed [profile] shows for a consumption: the container sibling exactly when the DAC
 * advertises native DSD only in a container the Engine cannot send
 * ([DsdCapabilityScanner.DacDsdProfile.advertisesOnlyUnsendableNativeDsd]), otherwise the plain no-native-DSD
 * cause (which also covers native DSD offered only above the modulator's targets).
 */
internal fun consumedCauseOf(profile: DsdCapabilityScanner.DacDsdProfile): CreedConsumedCause =
    if (profile.advertisesOnlyUnsendableNativeDsd) CreedConsumedCause.UNSENDABLE_CONTAINER else CreedConsumedCause.NO_NATIVE_DSD

/**
 * The creed's witness trigger.
 * The `MODULATED_DSD` creed is only ever honoured on a DAC that
 * has been WITNESSED to carry a native DSD alternate at a rate the modulator produces (the ADMISSIBLE set: the one predicate
 * [fidelityPolicyRefusalFor] keys on it), so the first witnessed [DsdCapabilityScanner.DacDsdProfile] decides:
 *
 *  - **Cold start** ([coldStart]): a stored creed is NOT applied against the null-profile window (it would
 *    be consumed before the DAC is scanned - the very defect the deferred shape exists to prevent). The
 *    stored value waits as [pending]; Bit Perfect is the effective policy until a DAC is witnessed (USB
 *    playback is impossible before then, and the heretical road is unaffected). The DataStore is left
 *    byte-identical.
 *  - **A witnessed profile the creed can ride** ([onProfileWitnessed]): the pending creed is applied through
 *    the same typed admission as a selection (effect at the next track).
 *  - **A witnessed profile the creed cannot ride** (the engine's admission refuses it) while the creed is
 *    pending or current: the creed is CONSUMED - the store is rewritten to Bit Perfect (the nearer sibling,
 *    the same greyed software chain) together with the durable notice flag, and the effective policy
 *    follows. No held state, no re-apply; the listener re-selects the creed on a capable DAC.
 *  - **A witnessed profile whose rates were never READ** (the admission refuses the creed only for that cause,
 *    [FidelityPolicyRefusal.DAC_RATES_UNREAD]): the creed is HELD, not consumed - the one cause
 *    for which a creed is held rather than consumed. A current creed is replaced by Bit Perfect exactly as at
 *    cold start (unpersisted, no notice flag, no cause) and waits as [pending]; a pending creed keeps waiting. The
 *    DataStore stays byte-identical, and the next witnessed profile decides as usual: applied if the creed can ride
 *    it, consumed if it is truly incapable, held again if its rates are still unread.
 *  - A null profile (detach, or no scan yet) decides nothing: a detach never consumes (a persisted creed
 *    survives a detach), and a swap decides when the NEW DAC's profile is witnessed.
 *
 * **The invariant this class owns : the decision and its apply happen under ONE acquisition of
 * the service's policy-flip [lock].** [pending] and the selected policy are read INSIDE it, so an explicit
 * selection that landed while this decision waited (the explicit door holds the same lock across its store
 * write) is seen, not overwritten by a stale snapshot. [pending] is cleared here on
 * [ApplyOutcome.Applied], and by the locked body itself whenever the apply PERSISTED (the write-ahead runs
 * `clearPending` before the relay, so a persisting [ApplyOutcome.Ignored] has already cleared it and the
 * in-flight flip lands on the persisted value); the creed keeps waiting for the next witnessed profile only
 * when the apply did not persist (a pre-check or relay-level [ApplyOutcome.Refused], or a non-persisting
 * [ApplyOutcome.Ignored]). This class never touches the DataStore; the apply lambda is
 * `PlaybackService.applyFidelityPolicyLocked`, the body of the sole policy writer, and the pending value is
 * the STORED [FidelityPolicy] carried as a value (re-applying it names no policy literal, so the picker
 * stays the one production write path of the creed).
 */
internal class CreedWitnessTrigger(
    /** The service's `flipMutex`: the one lock every policy apply runs under. Never re-entered from [applyLocked]. */
    private val lock: Mutex,
    /** The service's selected (effective) policy now; read only while [lock] is held. */
    private val selectedPolicy: () -> FidelityPolicy,
    /**
     * The locked body of `PlaybackService.applyFidelityPolicy`: the sole policy writer. `persist = false`
     * leaves the store untouched; a non-null `consumedCause` raises the durable notice flag, with that cause
     * beside it, in the same store edit. Called with [lock] already held.
     */
    private val applyLocked: suspend (policy: FidelityPolicy, persist: Boolean, consumedCause: CreedConsumedCause?) -> ApplyOutcome,
) {
    /** The stored creed waiting for its first witnessed profile; null when nothing waits. */
    @Volatile
    var pending: FidelityPolicy? = null
        private set

    /**
     * The startup load of the stored policy: every value but the creed applies as before; the creed waits
     * and Bit Perfect stands in for it until a DAC is witnessed.
     */
    suspend fun coldStart(stored: FidelityPolicy) {
        lock.withLock {
            if (stored == FidelityPolicy.MODULATED_DSD) {
                pending = stored
                applyLocked(FidelityPolicy.BIT_PERFECT, false, null)
            } else {
                applyLocked(stored, false, null)
            }
        }
    }

    /** A policy was explicitly chosen (or consumed): nothing waits any longer. Called under [lock]. */
    fun clearPending() {
        pending = null
    }

    /** The first (and every later distinct) witnessed profile; null = nothing witnessed, nothing decided. */
    suspend fun onProfileWitnessed(profile: DsdCapabilityScanner.DacDsdProfile?) {
        if (profile == null) return
        lock.withLock {
            when (val decision = decideWitness(pending, profile, selectedPolicy())) {
                WitnessDecision.NoChange -> Unit
                is WitnessDecision.ApplyPending ->
                    if (applyLocked(decision.policy, false, null) is ApplyOutcome.Applied) pending = null
                is WitnessDecision.Consume ->
                    if (applyLocked(FidelityPolicy.BIT_PERFECT, true, decision.cause) is ApplyOutcome.Applied) pending = null
                is WitnessDecision.Hold ->
                    if (decision.standIn) {
                        // The cold-start shape: the creed waits as pending BEFORE Bit Perfect stands in, so a
                        // stand-in that does not land cleanly still leaves the creed waiting (Bit Perfect is
                        // never refused, and nothing here is persisted).
                        pending = decision.waiting
                        applyLocked(FidelityPolicy.BIT_PERFECT, false, null)
                    }
            }
        }
    }
}
