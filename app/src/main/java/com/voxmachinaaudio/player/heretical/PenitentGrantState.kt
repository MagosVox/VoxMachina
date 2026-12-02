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

// Grant-state classifier for Penitent session telemetry rows.
// Lives in heretical/ (charter.H1).
// Zero engine.* or audio.* imports.
package com.voxmachinaaudio.player.heretical

import android.util.Log
import com.voxmachinaaudio.player.heretical.diagnostics.HereticalPosture
import com.voxmachinaaudio.player.heretical.diagnostics.Transformation

/**
 * Five-value grant-state classifier for Penitent telemetry rows.
 *
 * Each value corresponds to the badge the listener saw at the end of the session:
 *
 * | [PenitentGrantState] | telemetry `value` | confessed badge |
 * |---|---|---|
 * | [STRICT] | `"strict"` | `PENITENT · GRANTED` (2-word) |
 * | [REPACK] | `"repack"` | `PENITENT · GRANTED · REPACK` |
 * | [RESAMPLE] | `"resample"` | `PENITENT · GRANTED · RESAMPLE` |
 * | [DSP] | `"dsp"` | `PENITENT · GRANTED · DSP` |
 * | [NATIVE] | `"native"` | `PENITENT · NATIVE` (SHARED-native tier) |
 * | [DENIED] | `"denied"` | `PENITENT · DENIED` |
 *
 * Precedence rule (DSP > RESAMPLE > REPACK) is applied in [fromPosture] for both granted tiers.
 * The SHARED-native tier ([HereticalPosture.PenitentNative]) records [NATIVE] when no Engine-layer
 * transformation was applied, and the same transformation modifier (DSP/RESAMPLE/REPACK) when one was
 * — a SHARED-native session PLAYED natively, so it must NOT record [DENIED] (which would be a false
 * telemetry record for a played session).
 *
 * **Enum placement:** lives in `heretical/` — NOT in `data.sanctum`, which must stay
 * free of `heretical.*` imports (charter.H1).
 */
public enum class PenitentGrantState(
    /** The string written to the `value` column of `penitent_listening` / `penitent_completion` rows. */
    val telemetryValue: String,
) {
    /**
     * `PENITENT · GRANTED` — the granted stream realized the source rate and depth with no
     * [Transformation] (no resample, no repack, no DSP). Channel conform, when present, is
     * source preparation upstream of the petition — disclosed by the card's CHANNEL CONFORM
     * row, outside this state's claim.
     */
    STRICT("strict"),

    /** `PENITENT · GRANTED · REPACK` — format repacked, no resample. */
    REPACK("repack"),

    /** `PENITENT · GRANTED · RESAMPLE` — rate resampled (incl. DSD decimate path). */
    RESAMPLE("resample"),

    /** `PENITENT · GRANTED · DSP` — DSP active. */
    DSP("dsp"),

    /**
     * `PENITENT · NATIVE` — SHARED-native tier accepted: the source rate was realized on a SHARED
     * stream (mixer in path, firmware-carried), with no Engine-layer [Transformation] (rate/depth/DSP;
     * channel conform is source preparation outside this claim). Played natively;
     * distinct from [DENIED].
     */
    NATIVE("native"),

    /** `PENITENT · DENIED` — petition not honored (rate not accepted), or mid-session degrade to denied. */
    DENIED("denied"),
    ;

    companion object {
        private const val TAG = "PenitentGrantState"

        /**
         * Classify a [HereticalPosture] captured at outcome-determination into the
         * five-value grant-state.
         *
         * ## Source requirement
         *
         * This MUST be called with `session.terminalPosture` — the posture captured INSIDE
         * `start()` at the moment the loop determines its terminal outcome, BEFORE the teardown
         * `finally` emits [HereticalPosture.Closed]. Do NOT pass `postureFlow.value` (races to
         * `Closed`) or `currentDiagSnapshot().posture` (frozen `Selecting` on the granted path).
         *
         * ## Defensive exhaustion
         *
         * [HereticalPosture.Selecting], [HereticalPosture.Reconnecting], and
         * [HereticalPosture.Closed] MUST NOT be the captured terminal value (capture happens
         * at outcome-determination when posture is `PenitentGranted` or `PenitentDenied`).
         * If observed defensively, they map to [DENIED] and log a warning — exclusive was not
         * held at the end.
         *
         * @param posture The terminal posture from `session.terminalPosture`.
         * @return The five-value grant-state.
         */
        internal fun fromPosture(posture: HereticalPosture?): PenitentGrantState {
            if (posture == null) {
                // terminalPosture was never captured (session torn down before outcome-determination).
                // Defensive: no grant was held → DENIED.
                Log.w(TAG, "fromPosture: null terminalPosture — mapping to DENIED (WL-I4 defensive)")
                return DENIED
            }
            return when (posture) {
                is HereticalPosture.PenitentGranted ->
                    transformationState(posture.transformation, noTransform = STRICT)
                // SHARED-native tier PLAYED natively — record NATIVE (or the
                // transformation modifier), NEVER DENIED.
                is HereticalPosture.PenitentNative ->
                    transformationState(posture.transformation, noTransform = NATIVE)
                is HereticalPosture.PenitentDenied -> DENIED
                is HereticalPosture.Resigned -> {
                    // Resigned is HERETICAL-only; must not reach a PENITENT grant-state classifier.
                    Log.w(TAG, "fromPosture: Resigned posture reached PENITENT classifier — mapping to DENIED (not exclusive)")
                    DENIED
                }
                HereticalPosture.Selecting, HereticalPosture.Reconnecting, HereticalPosture.Closed -> {
                    Log.w(TAG, "fromPosture: out-of-vocabulary terminal posture $posture — mapping to DENIED (WL-I4 defensive)")
                    DENIED
                }
            }
        }

        /**
         * Map a granted/native tier's [Transformation] to its grant-state modifier, applying the
         * precedence rule (DSP > RESAMPLE > REPACK). [noTransform] is the state for a null
         * transformation — [STRICT] for the EXCLUSIVE-granted tier, [NATIVE] for the SHARED-native
         * tier (the only difference between the two tiers' classification). Shared so the two tiers
         * cannot drift apart.
         */
        private fun transformationState(
            t: Transformation?,
            noTransform: PenitentGrantState,
        ): PenitentGrantState = when {
            t == null -> noTransform
            // DSP highest precedence (DSP > RESAMPLE > REPACK)
            t is Transformation.DspProcessing -> DSP
            // Resample family (includes DSD decimate path)
            t is Transformation.Resample ||
            t is Transformation.ResampleAndRepack ||
            t is Transformation.DsdDecimateAndResample -> RESAMPLE
            // Repack (widen at decode or narrow at sink, no resample)
            t is Transformation.Repack -> REPACK
            // (There is no Headroom variant — a float passthrough is now
            // untouched on the rate/depth/DSP axis; channel conform, when present, is disclosed
            // separately → null transformation → STRICT, handled by the null arm above.)
            // Unknown Transformation variant — conservative DSP claim
            else -> DSP
        }
    }
}
