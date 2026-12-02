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

import com.voxmachinaaudio.player.audio.ReplayGainMode
import com.voxmachinaaudio.player.audio.ReplayGainScalar
import com.voxmachinaaudio.player.audio.diagnostics.ReplayGainTagParser
import com.voxmachinaaudio.player.engine.gain.NormalizationSource
import com.voxmachinaaudio.player.engine.gain.RgSink
import com.voxmachinaaudio.player.engine.gain.appliedNormalization
import com.voxmachinaaudio.player.heretical.diagnostics.HereticalNormalizationSource
import com.voxmachinaaudio.player.heretical.session.RgComputed

/**
 * Side-effect-free NormalizationSource-aware gain decision core for the heretical
 * `computeRg` seam.
 *
 * **Selector-aware.** `PlaybackService`'s injected `computeRg` lambda (the
 * boundary computation [com.voxmachinaaudio.player.heretical.session.HereticalSessionFactory]
 * calls) must consult the live [NormalizationSource], not only `cachedRgEnabled`/`cachedRgMode` + the
 * track's decoded tag floats: otherwise ReplayGain would keep applying under LOUDNESS on the
 * heretical road while Settings/Charta claim LOUDNESS is active (breaking "at most one
 * normalization source fires"), or, on the inverse mis-wiring, nothing would apply at all.
 *
 * **Extracted as a side-effect-free core (house convention).** Mirrors
 * [com.voxmachinaaudio.player.engine.gain.NormalizationSiblingFlip]'s own documented
 * rationale: "pulling ViewModel/service business logic into a testable core whenever the
 * caller itself requires a bound engine/service to exercise" — `PlaybackService` cannot be
 * constructed in a plain-JVM unit test (see
 * [com.voxmachinaaudio.player.service.PlaybackServiceRgLambdaWiringTest]'s own KDoc for
 * the full infeasibility rationale), so the DECISION LOGIC lives here, fully testable in
 * isolation, while `PlaybackService.computeHereticalGain` remains a thin wrapper supplying
 * live state (the `@Volatile` mirrors, the async DAO-refresh trigger) and delegating here
 * for the actual computation.
 *
 * **Dispatch (at most one normalization source fires):**
 * - [NormalizationSource.NONE] — unity, inactive, no label (mirrors
 *   [com.voxmachinaaudio.player.engine.gain.GainController]'s own covenant-side NONE
 *   handling: no gain stage applied at all).
 * - [NormalizationSource.REPLAYGAIN] — the plain ReplayGain path:
 *   [ReplayGainTagParser.fromNativeFloats] → [ReplayGainScalar.compute].
 * - [NormalizationSource.LOUDNESS] — [GainSourceCascade.select] against the caller-supplied
 *   pre-resolved measurement (`measuredLufs`/`measuredTruePeakDbtp`, `null` when no
 *   measurement is cached yet for the current track) ALONGSIDE this call's own decoded tag
 *   floats as the tag-bootstrap fallback input — preserving the cascade's full
 *   Measured > TagBootstrap > SafeDuck order even when no stored measurement exists (a
 *   `null` measurement correctly falls through to tag-bootstrap using THIS call's own
 *   tags, never a bare unity default masquerading as "measured").
 *
 * `modeLabel` under LOUDNESS reads `"Loudness"` — distinguishing it from RG's `"Track"`/
 * `"Album"` labels in diagnostics text, though [RgComputed] itself and the Pipeline Card's
 * `"REPLAY GAIN"` stage title are `heretical/`-owned surfaces this resolver leaves untouched
 * (the stage TITLE remaining generically labeled is a display limitation, not a
 * gain-correctness defect; the VALUE APPLIED is what this resolver decides).
 */
internal object HereticalGainResolver {

    /**
     * Resolve the gain to apply on the heretical road for one `computeRg` call.
     *
     * @param normalizationSource The live selector value at the instant of this call.
     * @param trackGainDb/trackPeak/albumGainDb/albumPeak The track's own decoded RG tag
     *   floats (NaN = absent), exactly as `computeRg`'s injected-lambda signature receives
     *   them from [com.voxmachinaaudio.player.heretical.session.HereticalSessionFactory].
     * @param isOpus RG's Opus NaN-gate belt-and-suspenders flag — passed through unchanged.
     * @param rgEnabled/rgMode The REPLAYGAIN-arm's store-sourced mirrors (`cachedRgEnabled`/
     *   `cachedRgMode` in `PlaybackService`) — consulted ONLY when [normalizationSource] ==
     *   REPLAYGAIN.
     * @param measuredLufs/measuredTruePeakDbtp The LOUDNESS-arm's pre-resolved cache
     *   (`null` when no measurement is cached for the current track yet, or no library
     *   songId exists) — consulted ONLY when [normalizationSource] == LOUDNESS. This
     *   function performs NO I/O of its own; the caller is responsible for keeping this
     *   cache warm (see `PlaybackService.refreshHereticalLoudnessSelectionIfStale`).
     */
    fun resolve(
        normalizationSource: NormalizationSource,
        trackGainDb: Float,
        trackPeak: Float,
        albumGainDb: Float,
        albumPeak: Float,
        isOpus: Boolean,
        rgEnabled: Boolean,
        rgMode: ReplayGainMode,
        measuredLufs: Double?,
        measuredTruePeakDbtp: Double?,
        creditDb: Float = 0f,
    ): RgComputed {
        return when (normalizationSource) {
            NormalizationSource.NONE ->
                RgComputed(linear = 1.0f, active = false, modeLabel = null, source = HereticalNormalizationSource.NONE)

            NormalizationSource.REPLAYGAIN -> {
                val tags = ReplayGainTagParser.fromNativeFloats(trackGainDb, albumGainDb, trackPeak, albumPeak)
                val linear = ReplayGainScalar.compute(rgEnabled, rgMode, tags, isOpus)
                val active = rgEnabled && linear != 1.0f
                val modeLabel: String? = if (active) when (rgMode) {
                    ReplayGainMode.TRACK -> "Track"
                    ReplayGainMode.ALBUM -> "Album"
                } else null
                RgComputed(linear = linear, active = active, modeLabel = modeLabel, source = HereticalNormalizationSource.REPLAYGAIN)
            }

            NormalizationSource.LOUDNESS -> {
                val tags = ReplayGainTagParser.fromNativeFloats(trackGainDb, albumGainDb, trackPeak, albumPeak)
                val resolved = GainSourceCascade.select(
                    measuredLufs = measuredLufs,
                    measuredTruePeakDbtp = measuredTruePeakDbtp,
                    sessionTags = tags,
                )
                // At credit 0, or for any selection but a Measured one
                // (TagBootstrap, SafeDuck), the gain is today's capped gainLinear ITSELF, a short-circuit and not a recomputation. Above 0 on a
                // Measured selection the gain is the DIGITAL applied level of want + credit, bounded by the file's own true-peak ceiling (a boost holds at
                // 10^(-TP/20); no valid peak, no boost; a cut is unbounded; no lever and no duck on this lane: the phone's volume is the phone's), and the
                // returned level is read from that same call.
                val measured = resolved as? GainSourceCascade.Selection.Measured
                if (creditDb > 0f && measured != null) {
                    val applied = appliedNormalization(
                        sink = RgSink.DIGITAL,
                        wantDb = measured.wantDb,
                        creditDb = creditDb,
                        ceilingDb = measured.ceilingDb,
                        peakValid = measured.peakValid,
                        volumeDb = 0f,
                        range = null,
                    )
                    val appliedLinear = Math.pow(10.0, applied.appliedDb.toDouble() / 20.0).toFloat()
                    val creditedActive = appliedLinear != 1.0f
                    RgComputed(
                        linear = appliedLinear,
                        active = creditedActive,
                        modeLabel = if (creditedActive) "Loudness" else null,
                        source = HereticalNormalizationSource.LOUDNESS,
                        returnedDb = applied.returnedDb,
                    )
                } else {
                    val linear = resolved.gainLinear
                    val active = linear != 1.0f
                    RgComputed(
                        linear = linear,
                        active = active,
                        modeLabel = if (active) "Loudness" else null,
                        source = HereticalNormalizationSource.LOUDNESS,
                    )
                }
            }
        }
    }
}
