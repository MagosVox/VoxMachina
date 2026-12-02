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
 * Diagnostic outcome of the rate switch decision for a session.
 *
 * Surfaced in [PacingDiagnostics] and the diagnostics export.
 * Per-session truth — set after session creation, reflects the
 * final resolved rate path.
 *
 * "Accepted" means the USB SET_CUR control transfer returned >= 0.
 * It does NOT mean the device operates correctly at the new rate.
 */
enum class RateSwitchOutcome {
    /** Scan-time rate used. No switch attempted. */
    BASELINE,
    /** Registry-proven KNOWN_SWITCHABLE. Switched via session SET_CUR. */
    PROVEN_SWITCHED,
    /** Unknown device. Provisional SET_CUR accepted. Native rate. */
    PROVISIONAL_ACCEPTED,
    /** Unknown device. Provisional SET_CUR failed. Retried at baseline. */
    PROVISIONAL_FAILED_RETRIED,
    /**
     * UAC1 device. The endpoint-addressed SET_CUR (USB Audio 1.0 §5.2.3.2.3.1 Sampling
     * Frequency Control (parameter block Table 5-58; the Set/Get Endpoint Control request
     * layouts are Tables 5-56 / 5-57 under §5.2.3.2.1 / §5.2.3.2.2))
     * issued by the post-`sink.open()` UAC1 configurator was accepted (controlTransfer == 3),
     * switching the session to a non-baseline rate. Distinct from [PROVISIONAL_ACCEPTED], which is the
     * UAC2 clock-entity pre-session probe path; UAC1 has no GET_RANGE witness and programs the
     * rate on the opposite side of `sink.open()`. The accepted rate is carried in
     * [PacingDiagnostics.uac1RateSwitchAcceptedHz].
     */
    UAC1_SWITCHED,
}
