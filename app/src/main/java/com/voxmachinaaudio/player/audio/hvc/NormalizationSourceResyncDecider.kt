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

import com.voxmachinaaudio.player.engine.gain.NormalizationSource
import com.voxmachinaaudio.player.engine.gain.RgSink

/**
 * Side-effect-free decision logic for the HVC stale-gain-on-selector-flip cure.
 *
 * **The bug this closes.** No collector observed
 * [com.voxmachinaaudio.player.engine.PlaybackEngine.normalizationSourceFlow]
 * in `PlaybackService` — an LN↔RG flip while [RgSink.HARDWARE] was the live
 * sink left the Feature Unit holding the PRIOR source's baked-in dB offset
 * indefinitely, while the readout already claimed the NEW source's value.
 * The dispatch this decider gates reads the HEARD source,
 * `PlaybackEngine.heardNormalizationGainDbForHvc`: a flip inside a pending window
 * reaches the DAC at the boundary. This is the [NormalizationSource]
 * sibling of [HvcRgResyncDecider] — extracted the same way, for the same
 * testable-boundary reason (path-level proof).
 *
 * **Unlike [HvcRgResyncDecider], [NormalizationSource] carries no sink
 * information of its own** — [RgSink] (which sink is live) and
 * [NormalizationSource] (which feature is the active source) are orthogonal
 * axes. The decision here is therefore: did the SOURCE change,
 * AND is [RgSink.HARDWARE] the CURRENTLY-live sink (read independently,
 * at transition time)? Both conditions are required — a source flip while
 * DIGITAL or DISABLED is live has no HVC-side stale-gain hazard (the PCM
 * scalar path re-reads the DIGITAL-gated pair (factor and ceiling) —
 * [com.voxmachinaaudio.player.engine.gain.GainController.effectiveNormalizationPair],
 * pushed through the controller's split normalization channel on every gain push
 * — fresh; there is no baked-in FU offset to go stale for those sinks).
 *
 * That claim is true-as-scoped, not the whole story. `computeLinearGain` re-reading
 * fresh is only half the picture:
 * [com.voxmachinaaudio.player.engine.gain.GainController.loudnessLinear] ITSELF is not
 * re-pushed on a mid-track flip by anything upstream of this decider. The digital reseed and
 * the HARDWARE-sink late correction for a flip both live in `PlaybackService`'s
 * `normalizationSourceFlow` collector, via
 * [com.voxmachinaaudio.player.engine.PlaybackEngine.reseedLoudnessGainForCurrentTrack]
 * (called beside this decider's own `dispatchHvcResyncCoalesced` dispatch).
 *
 * **No I/O.** This object performs no USB transfers, no coroutine dispatch,
 * and holds no state.
 */
internal object NormalizationSourceResyncDecider {

    /**
     * Returns true if a transition from [prev] to [new] normalization source,
     * while [currentSink] is the live [RgSink], requires a corrective HVC
     * SET_CUR dispatch.
     *
     * Decision: true iff `prev != new` AND `currentSink == HARDWARE`.
     * Self-transitions never dispatch, regardless of sink. A transition
     * while the sink is DIGITAL or DISABLED never dispatches (class KDoc —
     * no FU offset to go stale for those sinks).
     */
    fun shouldDispatchNormalizationSourceResync(
        prev: NormalizationSource,
        new: NormalizationSource,
        currentSink: RgSink,
    ): Boolean = prev != new && currentSink == RgSink.HARDWARE
}
