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

package com.voxmachinaaudio.player.engine.regime

/**
 * Governs how the engine handles sample rate selection for per-track classification.
 *
 * Four-way decision (the single provisional case is split by USB Audio Class version —
 * UAC1 and UAC2 program the rate on opposite sides of `sink.open()`, so they are distinct
 * execution paths, not one flag):
 * - [PROVEN]: Registry says rateSwitchPrior=KNOWN_SWITCHABLE. Always switch. No retry.
 * - [UAC2_PROVISIONAL]: Unknown UAC2 device with a successful GET_RANGE witness
 *   (`clockRangeQuerySucceeded`) and the rate advertised. The engine issues a pre-session
 *   SET_CUR probe (clock-entity-addressed, before `sink.open()`). If accepted, the session
 *   proceeds at source rate; if rejected (STALL), the engine retries at scan-time baseline.
 *   The retry is fully internal — no external consumer sees the attempt or failure.
 * - [UAC1_PROVISIONAL]: Unknown UAC1 device for which the requested rate is advertised
 *   (discrete or within a continuous range). Reachability is the classifier's only question;
 *   whether SET_CUR fires (endpoint bmAttributes D0) and that it runs AFTER `sink.open()`
 *   (USB Audio 1.0 §5.2.3.2.3.1, the endpoint-addressed control) is the UAC1 configurator's
 *   concern, NOT this enum's. UAC1_PROVISIONAL must flow
 *   PAST the UAC2 pre-session SET_CUR probe — it is handled in the post-open configurator.
 * - [BASELINE_LOCKED]: No evidence, registry-locked, not advertised, or provisional already
 *   failed this connection. Scan-time rate only.
 *
 * "Accepted" means the USB control transfer returned >= 0. It does NOT mean the device
 * operates correctly at the new rate. Operational proof is the domain of
 * ClockProofEvaluator / RateSwitchState.
 */
enum class RateSwitchMode {
    PROVEN,
    UAC1_PROVISIONAL,
    UAC2_PROVISIONAL,
    BASELINE_LOCKED,
}


/** Per-session provisional diagnostics should reset on first entry only, not on retry. */
fun shouldResetProvisionalDiagnostics(rateSwitchOverride: RateSwitchMode?): Boolean =
    rateSwitchOverride == null

/**
 * Derive the diagnostic outcome from the per-session provisional state.
 *
 * [uac1AcceptedRateHz] is the rate the UAC1 post-`sink.open()` configurator's endpoint
 * SET_CUR proceeded at (USB Audio 1.0 §5.2.3.2.3.1); 0 when no SET_CUR was issued (D0-clear
 * endpoints or UAC2 sessions) and 0 on a REFUSED SetCurWitness,
 * so an E06 dossier never reads UAC1_SWITCHED. A UAC1 session has
 * `provisionalAttempted == false` (no UAC2 clock-entity pre-session probe), so without the
 * dedicated arm a UAC1-switched session would fall through to [RateSwitchOutcome.BASELINE].
 * The UAC1 arm sits after the UAC2 provisional arms and before the BASELINE fallthrough.
 */
fun deriveRateSwitchOutcome(
    rateSwitchPrior: com.voxmachinaaudio.player.audio.device.RateSwitchPrior,
    sessionRateDiffersFromScan: Boolean,
    provisionalAttempted: Boolean,
    provisionalAccepted: Boolean,
    uac1AcceptedRateHz: Int = 0,
): RateSwitchOutcome = when {
    rateSwitchPrior == com.voxmachinaaudio.player.audio.device.RateSwitchPrior.KNOWN_SWITCHABLE
        && sessionRateDiffersFromScan -> RateSwitchOutcome.PROVEN_SWITCHED
    provisionalAttempted && provisionalAccepted -> RateSwitchOutcome.PROVISIONAL_ACCEPTED
    provisionalAttempted && !provisionalAccepted -> RateSwitchOutcome.PROVISIONAL_FAILED_RETRIED
    uac1AcceptedRateHz != 0 && sessionRateDiffersFromScan -> RateSwitchOutcome.UAC1_SWITCHED
    else -> RateSwitchOutcome.BASELINE
}
