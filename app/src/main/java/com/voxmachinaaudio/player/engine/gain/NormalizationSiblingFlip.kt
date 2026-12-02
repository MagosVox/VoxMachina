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
 * Side-effect-free cross-feature mutual-exclusion decision core.
 *
 * The generalization of the RG sibling-flip
 * mechanism (two RG sinks, one selector) across the two normalization
 * FEATURES (ReplayGain vs. Loudness Normalization, one [NormalizationSource]
 * selector each ride). Extracted as a side-effect-free decision function so it is testable
 * where the ViewModel itself requires a bound engine to exercise (the
 * exact reason [SettingsViewModel]'s existing `DirectFacadeUnderTest` bypass
 * pattern cannot reach these two new toggle methods without a live engine).
 *
 * **Two entry points, one law:** at most one of
 * [com.voxmachinaaudio.player.engine.gain.NormalizationSource.REPLAYGAIN] /
 * [com.voxmachinaaudio.player.engine.gain.NormalizationSource.LOUDNESS]
 * is ever active — turning one feature's toggle ON always claims the
 * source unconditionally (the listener's explicit gesture wins); turning a
 * feature's toggle OFF only clears the source back to [NormalizationSource.NONE]
 * if THAT feature was actually the one holding it (never clobbering the
 * OTHER feature's independently-active state, e.g. a listener who taps the
 * RG toggle off while LOUDNESS is the active source must not silently
 * disable Loudness Normalization).
 */
public object NormalizationSiblingFlip {

    /** The two writes [decideReplayGainToggle] / [decideLoudnessToggle]
     *  instruct the caller to perform. Either field may be `null` — meaning
     *  "make no write to that selector at all" — never a value repeating the
     *  current state as a no-op write (the caller only writes when this
     *  class says there is genuinely something to change). */
    public data class Decision(
        val rgSink: RgSink? = null,
        val normalizationSource: NormalizationSource? = null,
    )

    /**
     * Decide the writes for a ReplayGain toggle gesture.
     *
     * @param requestedSink The sink the toggle gesture requests
     *   ([RgSink.DIGITAL] / [RgSink.HARDWARE] when turning ON; [RgSink.DISABLED]
     *   when turning OFF).
     * @param currentSource The [NormalizationSource] selector's value at the
     *   instant of this gesture (read BEFORE this decision, so a caller
     *   composing this with [decideLoudnessToggle] in the same test can
     *   assert against a known prior state).
     */
    public fun decideReplayGainToggle(
        requestedSink: RgSink,
        currentSource: NormalizationSource,
    ): Decision {
        if (requestedSink != RgSink.DISABLED) {
            // Turning RG on (either sink) unconditionally claims the source —
            // the listener's explicit RG gesture always wins (class KDoc).
            return Decision(rgSink = requestedSink, normalizationSource = NormalizationSource.REPLAYGAIN)
        }
        // Turning RG off — only clear the shared source if RG was the one
        // holding it; a LOUDNESS-active state is never clobbered by this
        // toggle turning off (that would silently disable a feature the
        // listener never touched via this control).
        val sourceWrite = if (currentSource == NormalizationSource.REPLAYGAIN) NormalizationSource.NONE else null
        return Decision(rgSink = RgSink.DISABLED, normalizationSource = sourceWrite)
    }

    /**
     * Decide the writes for a Loudness Normalization toggle gesture — the
     * sink-aware mirror of [decideReplayGainToggle]. Same 2-parameter shape as its RG sibling: [requestedSink] of
     * [RgSink.DIGITAL] / [RgSink.HARDWARE] means "the listener tapped this
     * section's LN toggle ON, claiming that section's sink"; [RgSink.DISABLED]
     * means "turned OFF."
     *
     * **Load-bearing divergence from [decideReplayGainToggle]:**
     * unlike RG, Loudness Normalization never OWNS the sink selector — the
     * off-branch here returns `rgSink = null` (no write), NEVER
     * `rgSink = RgSink.DISABLED`. RG's off-branch writes `DISABLED` because
     * RG is the sink's owning feature; copying that line into this function
     * would clobber an independently-active RG-on-that-sink state the moment
     * a listener taps LN off. See the
     * class KDoc "never clobbering the OTHER feature's independently-active
     * state."
     *
     * @param requestedSink The sink the toggle gesture requests — the
     *   section's own sink ([RgSink.DIGITAL] for the DVC-section toggle,
     *   [RgSink.HARDWARE] for the HVC-section toggle) when turning ON;
     *   [RgSink.DISABLED] when turning OFF.
     * @param currentSource The [NormalizationSource] selector's value at the
     *   instant of this gesture (read BEFORE this decision).
     *
     * **Heretical caller discard obligation:** the
     * Heretical LN toggle has no sink of its own — its caller passes a
     * placeholder [RgSink.DIGITAL]/[RgSink.DISABLED] purely to select the
     * ON/OFF branch and MUST discard `decision.rgSink` entirely (never apply
     * it via a sink setter), applying only `decision.normalizationSource`.
     * Mirrors the Heretical RG arm's identical discard of
     * [decideReplayGainToggle]'s `rgSink` field. Applying the Heretical
     * caller's `rgSink` would clobber an independently-active RG-on-HARDWARE
     * (or RG-on-DIGITAL) selection on an unrelated policy.
     */
    public fun decideLoudnessToggle(
        requestedSink: RgSink,
        currentSource: NormalizationSource,
    ): Decision {
        if (requestedSink != RgSink.DISABLED) {
            // Turning LN on (either sink) unconditionally claims the source —
            // the listener's explicit LN gesture always wins (class KDoc),
            // riding whichever sink that section's toggle represents.
            return Decision(rgSink = requestedSink, normalizationSource = NormalizationSource.LOUDNESS)
        }
        // Turning LN off — rgSink is NEVER written here (LN does
        // not own the sink selector; writing DISABLED would clobber an
        // independently-active RG-on-that-sink state). Only clear the shared
        // source if LOUDNESS was the one holding it; an independently-active
        // RG selection is never touched by this toggle.
        val sourceWrite = if (currentSource == NormalizationSource.LOUDNESS) NormalizationSource.NONE else null
        return Decision(rgSink = null, normalizationSource = sourceWrite)
    }
}
