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

package com.voxmachinaaudio.player.audio.hvc

import com.voxmachinaaudio.player.engine.gain.RgSink

/**
 * Pure decision logic for the sink-transition resync decision
 *
 * Extracted from `PlaybackService`'s service-side `engine.rgSinkFlow` collector to
 * provide a testable boundary for the sink-transition resync decision.
 *
 * **Why a HARDWARE-involved transition needs a corrective SET_CUR:** when the
 * listener flips RG between DIGITAL, HARDWARE, and DISABLED, the FU's baked-in offset
 * must converge to the new sink's policy. Without an explicit dispatch:
 *
 * - `HARDWARE → DIGITAL` / `HARDWARE → DISABLED`: the FU retains the old
 *   `userSetpoint + rgOffset` while [GainController.computeLinearGain] now also
 *   applies the offset via PCM (for DIGITAL) or zero offset (for DISABLED). On
 *   DIGITAL the listener would hear RG applied twice; on DISABLED the FU still
 *   includes a stale offset.
 * - `DIGITAL → HARDWARE` / `DISABLED → HARDWARE`: the FU holds the bare
 *   `userSetpoint` while the new policy requires `userSetpoint + rgOffset` baked in.
 *   Without resync the listener hears RG cease until the next user gesture.
 *
 * Non-HARDWARE transitions (`DIGITAL ↔ DISABLED`) leave the FU as the bare
 * `userSetpoint` in both states — no HVC SET_CUR needed; the change is entirely
 * realised on the PCM scalar path via [GainController.computeLinearGain].
 *
 * **No I/O.** This object performs no USB transfers, no coroutine dispatch, and
 * holds no state.
 */
internal object HvcRgResyncDecider {

    /**
     * Returns true if a transition from [prev] to [new] requires a corrective HVC
     * SET_CUR dispatch.
     *
     * Decision: true iff `prev != new` AND (`prev == HARDWARE` OR `new == HARDWARE`).
     * Self-transitions return false; non-HARDWARE-involved transitions return false.
     */
    fun shouldDispatchHvcRgResync(prev: RgSink, new: RgSink): Boolean =
        prev != new && (prev == RgSink.HARDWARE || new == RgSink.HARDWARE)
}
