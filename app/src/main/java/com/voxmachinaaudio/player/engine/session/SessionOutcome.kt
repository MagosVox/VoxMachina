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
 * Terminal disposition of a completed streaming session.
 */
enum class SessionOutcome {
    COMPLETED,
    CANCELLED,
    ERROR,
    PAUSE_DRAIN_FAILURE,
    /**
     * Engine-side dead-URI / probe failure / pipeline-build failure
     * surfaced as an auto-advance skip. Distinct from [COMPLETED] (which collides with
     * `_immediateCutPending` branch semantics in PlaybackQueueCoordinator) and from [ERROR]
     * (silent stall). PlaybackQueueCoordinator routes this outcome to the same auto-advance
     * behavior the regime-rejection ladder uses, WITHOUT triggering `_immediateCutPending`
     * suppression.
     */
    SKIPPED,
}
