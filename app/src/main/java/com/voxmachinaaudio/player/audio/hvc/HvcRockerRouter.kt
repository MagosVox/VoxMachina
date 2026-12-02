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

/**
 * Rocker Priority Rule routing helper.
 *
 * Encapsulates the routing decision for the physical volume rocker as a pure function,
 * enabling direct unit testing of the routing predicate without constructing [PlaybackService].
 *
 * **Rocker Priority Rule table:**
 * | HVC present? | DVC enabled? | Rocker actuates |
 * |---|---|---|
 * | No  | —   | DIGITAL (DVC sink / existing behavior) |
 * | Yes | Yes | DIGITAL (DVC frozen; HVC setpoint persists) |
 * | Yes | No  | HARDWARE (HVC sink; SET_CUR dispatched) |
 *
 * When HVC is present AND DVC is disabled, the rocker routes to the HVC sink.
 * All other cases route to the DVC (digital) sink — including the case where DVC is
 * enabled with HVC present (rocker moves DVC; HVC is frozen at last-committed level).
 *
 * **Paper-trace note (§FR sub-axis):** [chooseSink] is the canonical routing function.
 * The FR paper-trace follows the call from `PlaybackService.onAdjustVolume` invocation
 * → `chooseSink(hvcPresent, dvcEnabled)` → [HvcSink.HARDWARE] or [HvcSink.DIGITAL].
 * Both arguments are read LIVE at invocation.
 */
public object HvcRockerRouter {

    /** Sink selection result for the Rocker Priority Rule. */
    public enum class HvcSink { HARDWARE, DIGITAL }

    /**
     * Apply the Rocker Priority Rule and return the active sink.
     *
     * @param hvcPresent  True when the classifier classified the attached DAC as HVC-capable.
     *                    Read live at invocation, not captured at VolumeProvider install time.
     * @param dvcEnabled  True when digital volume is EFFECTIVELY engaged: the stored toggle masked
     *                    by the SESSION's policy posture (`PlaybackEngine.digitalVolumeEffective`, the
     *                    one derivation). Read live at invocation.
     * @return [HvcSink.HARDWARE] when HVC routes to the Feature Unit; [HvcSink.DIGITAL] otherwise.
     */
    public fun chooseSink(hvcPresent: Boolean, dvcEnabled: Boolean): HvcSink =
        if (hvcPresent && !dvcEnabled) HvcSink.HARDWARE else HvcSink.DIGITAL
}
