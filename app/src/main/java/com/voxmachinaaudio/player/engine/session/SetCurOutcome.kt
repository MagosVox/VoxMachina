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

package com.voxmachinaaudio.player.engine.session

/**
 * Version-pure SET_CUR execution outcome.
 *
 * Execution is split into two version-pure configurators
 * ([Uac2StreamConfigurator], [Uac1StreamConfigurator]); each returns one of these
 * outcomes, and [PacedStreamingSession] performs a single write-once assignment of
 * the shared diagnostic fields from the version-appropriate outcome (no lie window).
 *
 * The common base carries only the two fields BOTH versions populate
 * (`succeeded`, `resultCode`). Version-specific telemetry lives on the subclasses:
 * UAC2 carries clock readback / clock-valid poll / selector-control counts; UAC1
 * carries the accepted rate. PSS reads the subclass-only fields
 * through the version-typed outcome handle, defaulting to the inert value when the
 * other version ran (e.g. `clockValidPollResult` defaults to UNSUPPORTED for UAC1).
 */
sealed class SetCurOutcomeCommon(val succeeded: Boolean, val resultCode: Int) {
    /** No SET_CUR was issued (neither configurator ran — e.g. non-UAC2/non-UAC1 path). */
    object SKIPPED : SetCurOutcomeCommon(false, 0)
}

/**
 * Outcome of [Uac2StreamConfigurator.configurePreOpen] — the UAC2 Clock Source path.
 * Carries the full UAC2 telemetry:
 * clock readback rate, clock-valid poll result + elapsed, and selector-control counts.
 */
class Uac2SetCurOutcome(
    succeeded: Boolean,
    resultCode: Int,
    /** Clock rate read back via GET_CUR after SET_CUR. Null if unsupported or skipped. */
    val clockReadbackRateHz: Int?,
    /** CS_CLOCK_VALID_CONTROL poll result. */
    val clockValidPollResult: ClockValidPollResult,
    /** Wall-clock ms spent polling clock lock status. */
    val clockValidPollElapsedMs: Long,
    /** Number of SET_CUR(CS_CLOCK_SELECTOR_CONTROL) transfers attempted this session. */
    val selectorControlsIssued: Int,
    /** Number of SET_CUR(CS_CLOCK_SELECTOR_CONTROL) transfers that returned an error. */
    val selectorControlsFailed: Int,
) : SetCurOutcomeCommon(succeeded, resultCode)

/**
 * Outcome of [Uac1StreamConfigurator.configurePostOpen] — the UAC1 endpoint path
 * (USB Audio 1.0 §5.2.3.2.3.1, the endpoint-addressed Sampling Frequency Control).
 *
 * @param acceptedRateHz the rate the session proceeds at (the diagnostic input,
 *   surfaced as PSS.uac1RateSwitchAcceptedHz). 0 when no SET_CUR was issued (D0-clear)
 *   AND 0 on a REFUSED witness (so `deriveRateSwitchOutcome` never paints UAC1_SWITCHED on
 *   an E06 dossier); `spec.sampleRateHz` on VERIFIED and on UNVERIFIED_ACCEPT alike (else
 *   a UAC1 rate switch would collapse to BASELINE in the readout).
 * @param witness what the Engine observed after the
 *   SET_CUR — the transfer rc and elapsed, the settle, the GET_CUR read series, and the
 *   verdict. Null exactly when no SET_CUR was issued (D0-clear). A refusal is
 *   `succeeded=false` + a [SetCurWitnessVerdict.Refused] on this record — not a new
 *   subclass, and not a throw from the configurator: `PacedStreamingSession` writes the
 *   record once and THEN throws, discriminating on the verdict, never on `succeeded`.
 */
class Uac1SetCurOutcome(
    succeeded: Boolean,
    resultCode: Int,
    val acceptedRateHz: Int,
    val witness: SetCurWitness? = null,
) : SetCurOutcomeCommon(succeeded, resultCode)
