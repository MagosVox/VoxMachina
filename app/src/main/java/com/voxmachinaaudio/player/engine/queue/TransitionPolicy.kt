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
 * Type of transition the engine intends to perform.
 * Policy belongs in the coordinator, not the state machine.
 */
enum class TransitionPolicy {
    /** Pre-warmed buffer eliminates decoder latency. For SAME_RENDER_REGIME,
     *  source swap without transport cycle (`Doctrine/TRANSITION_CHARTER.md` T1,
     *  SOURCE_SWAP; queue.TP4). For REGIME_BREAK, residual gap is hardware
     *  transport cycle only (T1, TRANSPORT_CYCLE; queue.TP4). */
    PREWARMED_HARD_CUT,

    /** The outgoing track's last frames are mixed with the incoming track's first
     *  frames under a constant-amplitude curve (Wide,
     *  float domain, RESERVOIR transport only). Reported only while a Passage really
     *  mixes, so no event or snapshot names a crossfade that does not sound. */
    CROSSFADE,
}
