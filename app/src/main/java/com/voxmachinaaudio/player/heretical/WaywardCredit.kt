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

// Credit discriminant for the wayward emit seam. Lives in heretical/ (charter.H1) —
// data.sanctum must stay free of heretical.* imports.
// Zero engine.* or audio.* imports.
package com.voxmachinaaudio.player.heretical

/**
 * Axis-family discriminant for wayward Sanctum emissions.
 *
 * Determines which axis family (`heretical_*` vs `penitent_*`) a session's telemetry
 * rows are credited to. Derived from the fidelity policy captured BEFORE `create()` is
 * called at [com.voxmachinaaudio.player.heretical.HereticalQueueWorker.startTrack]:
 *
 * ```kotlin
 * val credit = if (getPolicy() == FidelityPolicy.PENITENT) WaywardCredit.PENITENT else WaywardCredit.HERETICAL
 * ```
 *
 * This is total and exclusive on the family axis: a session under `policy == PENITENT`
 * writes ONLY `penitent_*` rows; under `policy == HERETICAL` writes ONLY `heretical_*` rows.
 * Grant-state (how clean the Penitent grant was) is a SEPARATE concern derived independently
 * from `session.terminalPosture` and is NOT part of this enum.
 *
 * **TOCTOU safety:** the policy StateFlow must not be re-read at the emit site — capture
 * `val credit` once before `create()` and thread it through both launch methods as a parameter.
 *
 * **Enum placement:** lives in `heretical/` alongside [HereticalSanctumEmitter],
 * [HereticalQueueWorker], [HereticalLifecycleManager] — NOT in `data.sanctum`, which must
 * stay free of `heretical.*` imports (charter.H1).
 */
public enum class WaywardCredit {
    /** Route to `heretical_*` axes — policy is [com.voxmachinaaudio.player.common.FidelityPolicy.HERETICAL]. */
    HERETICAL,

    /** Route to `penitent_*` axes — policy is [com.voxmachinaaudio.player.common.FidelityPolicy.PENITENT]. */
    PENITENT,
}
