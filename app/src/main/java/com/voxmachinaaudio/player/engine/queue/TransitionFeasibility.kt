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

package com.voxmachinaaudio.player.engine.queue

/**
 * Engine-computed render regime compatibility for a pending transition.
 *
 * Computed during pre-warm from [TransportRegime][com.voxmachinaaudio.player.engine.regime.TransportRegime]
 * data class equality. Two regimes are equal iff all fields match.
 * Never re-evaluated by consumers.
 *
 * Law TR1, sub-charter Law R2.
 */
enum class TransitionFeasibility {
    /** Current and next tracks share render regime.
     *  Continuous transition path lawful. `Doctrine/TRANSITION_CHARTER.md` T1
     *  (SOURCE_SWAP); queue.TP4. */
    SAME_RENDER_REGIME,
    /** Render regime differs. Full transport cycle required.
     *  `Doctrine/TRANSITION_CHARTER.md` T1 (TRANSPORT_CYCLE); queue.TP4.
     *  Sub-charter Law R1. */
    REGIME_BREAK,
    /** Feasibility was not computed. Transition was user-initiated (skip)
     *  or fell back to cold start without a pre-warmed comparison.
     *  Honest reporting — not a fallback. charter.§I.1. */
    UNKNOWN,
}
