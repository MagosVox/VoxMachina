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

package com.voxmachinaaudio.player.data.loudness

import com.voxmachinaaudio.player.engine.gain.NormalizationSource

/**
 * Side-effect-free measured-source provenance for the Pressing Sheet witness
 * row.
 *
 * **decimationDerived is derived at DISPLAY time from DSD-cohort membership
 * — no schema column.** A DSD track's measurement is
 * decimation-derived by construction (R128 over the decimated PCM);
 * [com.voxmachinaaudio.player.data.Song.isDsd]
 * already tells the caller this without persisting a redundant flag —
 * [LoudnessMeasurementEntity] carries no `decimationDerived` column (the
 * decoder's own [LoudnessMeasurementDecoder.Result.decimationDerived] is
 * decoder-Result-only, "NOT persisted").
 */
public data class MeasuredSourceProvenance(
    /** The active normalization source for this session/policy. */
    val normalizationSource: NormalizationSource,
    /** True when a store measurement exists for the current track (the
     *  cold-cascade's tier-1 "measured" state). Null when no store lookup
     *  has been performed for this track (e.g. LN inactive). */
    val hasStoredMeasurement: Boolean,
    /** True when the current track is a DSD source (display-time derivation
     *  from [com.voxmachinaaudio.player.data.Song.isDsd] — see class
     *  KDoc; never persisted, never a bare claim). Only meaningful when
     *  [hasStoredMeasurement] is true — a DSD track with no stored
     *  measurement yet is simply unmeasured, not "decimation-derived
     *  unmeasured." */
    val isDsd: Boolean,
    /** True when the store's tier resolved to [LoudnessProvenance.ASSAY_HARVEST]
     *  rather than [LoudnessProvenance.SCANNED] — the Charta assay harvested
     *  this measurement rather than the background scanner. */
    val provenance: LoudnessProvenance?,
    /** True when a called-for boost was refused or held by the track's
     *  true peak (no valid peak, or the peak's own ceiling — [boostLimit] says
     *  which) — disclosed rather than a bare claim:
     *  a track that "should" sound louder but doesn't must say
     *  why. Meaningful ONLY on the [displayTier] "Measured" tier — the
     *  cold-cascade's tag/safe fallback tiers never attempt a peak-bounded
     *  boost in the first place, so "refused" would be a category error
     *  there: the row that renders
     *  this must gate on `displayTier == "Measured"`, not render it
     *  unconditionally whenever the flag happens to be true. */
    val boostRefused: Boolean,
    /**
     * The raw, stored `integratedLufs` (LUFS) for
     * the current track — the Measured Loudness row's value, additive sibling of the
     * fields above (never derived from an applied/clamped gain). Null when
     * [hasStoredMeasurement] is false (no store row) — renders "Not measured"
     * (absence != fabrication), never a fabricated placeholder value.
     */
    val integratedLufs: Double? = null,
    /**
     * What held the track's called-for boost, read through the display mirror of the native normalization
     * law (`appliedNormalization`) for the live sink: no valid peak (`NO_PEAK`), held at the file's peak (`PEAK_CEILING`), or
     * `NONE`. Display-only; the HARDWARE sink names none here (the file's peak bounds nothing on the Feature Unit). The Charta's
     * disclosure line reads this, so "no valid peak" is said only when that is the cause. [boostRefused] is true exactly for
     * the first two.
     */
    val boostLimit: com.voxmachinaaudio.player.engine.gain.NormalizationLimit =
        com.voxmachinaaudio.player.engine.gain.NormalizationLimit.NONE,
) {
    /**
     * The cold-cascade tier this track currently resolves to, for display —
     * "Off" / "Measured" / "Not yet measured" — derived from
     * [hasStoredMeasurement] and [normalizationSource] alone (no
     * re-derivation of the cascade's own selection logic; this is a DISPLAY
     * label, not a gain decision).
     *
     * **Only two non-"Off" tiers, not three.** The
     * cold cascade's tag-probe and safe-default fallback tiers are
     * internal engine mechanics, invisible to a listener and indistinguishable
     * from one another at the Charta's remove — both simply mean "no store
     * measurement yet, playing at a provisional level." Collapsing them to
     * a single "Not yet measured" avoids fabricating a tag-vs-safe
     * distinction the listener has no way to verify and no reason to care
     * about, and keeps internal cascade-tier vocabulary off a listener-facing surface.
     */
    public val displayTier: String
        get() = when {
            normalizationSource == NormalizationSource.NONE -> "Off"
            hasStoredMeasurement -> "Measured"
            else -> "Not yet measured"
        }
}
