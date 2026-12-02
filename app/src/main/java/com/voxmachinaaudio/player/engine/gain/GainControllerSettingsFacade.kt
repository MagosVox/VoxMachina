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

package com.voxmachinaaudio.player.engine.gain

/**
 * Narrow write interface for the Settings layer.
 *
 * **Write authority contract:**
 * Only the Settings ViewModel implements this interface. All other callers — PlaybackService,
 * engine internals, diagnostic paths — MUST NOT write [GainController.setRgSink] or
 * [GainController.setHvcVolumeDb] directly. Both setters are `internal` on [GainController];
 * this facade is the sole public write surface for Settings-tier mutations.
 *
 * **Boot-restore carve-out.** The ONE permitted non-facade
 * writer is [PlaybackService.onCreate]'s session-start seed, which re-applies the persisted
 * [RgSink] (via [com.voxmachinaaudio.player.engine.PlaybackEngine.setRgSink]) before any
 * session builds — the mirror of the existing HVC-volume boot seed. This is a restore of a
 * value the Settings ViewModel itself previously wrote and persisted, not an independent
 * mutation, so it does not widen runtime write authority; it re-establishes it across a
 * process boundary. No non-SettingsViewModel caller
 * invokes the underlying `internal` setters outside the same module boundary, save this
 * single named boot-restore seam.
 *
 * **Sibling-flip semantics:** calling [setRgSink] with [RgSink.HARDWARE]
 * or [RgSink.DIGITAL] implicitly disables the sibling — single-selector semantics fall out
 * of [GainController.rgSink] being a [kotlinx.coroutines.flow.StateFlow] with one value at a
 * time. The Settings ViewModel may call [setRgSink] once per user gesture; no second call to
 * disable the old value is required.
 *
 * **Per-channel balance:** [setHvcBalanceLeftDb] and
 * [setHvcBalanceRightDb] are the balance-write authority. Both coerce to [-24..0] inside
 * [GainController]. The caller (Settings ViewModel) is responsible for also notifying
 * [PlaybackService] to dispatch the per-channel SET_CUR so the DAC's FU is updated
 * immediately. Balance offsets are additive to the base HVC setpoint and are applied only
 * at SET_CUR dispatch time — they do not feed back into the PCM scalar path (HVC is
 * post-pipeline hardware control).
 */
public interface GainControllerSettingsFacade {

    /**
     * Update the active ReplayGain sink.
     *
     * Delegates to [GainController.setRgSink] (internal). The Settings ViewModel is the only
     * implementation; DVC-section toggle calls this with [RgSink.DIGITAL]; HVC-section toggle
     * calls this with [RgSink.HARDWARE]; either toggle turning off calls this with [RgSink.DISABLED].
     *
     * @param sink The new [RgSink] selection.
     */
    public fun setRgSink(sink: RgSink)

    /**
     * Update the HVC volume setpoint in dB from the Settings slider.
     *
     * Implementations delegate to [PlaybackEngine.setHvcVolumeDbConverged], which applies DAC-range clamp + wRES snap via
     * [com.voxmachinaaudio.player.audio.hvc.HvcRangeClamp.clampAndSnap] internally
     * and updates the engine setpoint, before delegating to [GainController.setHvcVolumeDb]
     * (internal). Persistence is OWNED by the service-side `persistHvcVolume` helper,
     * gated on [HvcGestureOutcome.survived] — implementations MUST NOT persist directly. The Settings ViewModel dispatches the write via
     * [PlaybackService.dispatchHvcSetCurFromSettings] using the wire-clamped value
     * returned by the engine facade.
     *
     * @param db New setpoint in dB. The engine facade applies DAC-range clamping +
     *           wRES snap (authoritative); the dispatcher retains an additional
     *           defense-in-depth clamp for the
     *           defensive-only corner where `hvcVolumeRange == null` — a DAC that has
     *           NEVER completed an HVC interrogation (witness runs every attach, so this is not the fielded steady state).
     */
    public fun setHvcVolumeDb(db: Float)

    /**
     * Update the HVC left-channel balance offset in dB from the Settings slider.
     *
     * Delegates to [GainController.setHvcBalanceLeftDb] (internal). The caller (Settings ViewModel)
     * is responsible for also notifying [PlaybackService] to issue per-channel SET_CUR so the
     * DAC's Feature Unit is updated immediately.
     *
     * Balance is additive attenuation: 0 dB = no attenuation; -24 dB = maximum attenuation.
     * Will be coerced to [-24..0] by [GainController]. Applied at SET_CUR dispatch time only —
     * does not affect the PCM scalar path.
     *
     * @param db New left-channel balance offset in dB.
     */
    public fun setHvcBalanceLeftDb(db: Float)

    /**
     * Update the HVC right-channel balance offset in dB from the Settings slider.
     *
     * See [setHvcBalanceLeftDb] for full contract. Both methods share the same write authority
     * and coercion semantics.
     *
     * @param db New right-channel balance offset in dB.
     */
    public fun setHvcBalanceRightDb(db: Float)
}
