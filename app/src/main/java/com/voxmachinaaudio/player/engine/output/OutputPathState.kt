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

package com.voxmachinaaudio.player.engine.output

/**
 * Observable output path state — where audio is going.
 *
 * Derived from [CoordinatorSnapshot][com.voxmachinaaudio.player.engine.coordinator.CoordinatorSnapshot]
 * by [OutputPathController]. UI observes this via PlaybackDiagnostics.
 * Pure Kotlin (charter.§I.6).
 */
enum class OutputPathState {
    /** No USB DAC connected or permitted. Output path inactive. */
    IDLE,

    /** Native isochronous USB transport active. */
    USB_DAC,

    /**
     * Mid-switch silence window. Time-bounded (~2000ms, F12).
     * Law T13: transport must receive valid silence frames during this state.
     */
    TRANSITIONING,

    /** Awaiting USB permission grant from user. */
    PERMISSION_PENDING,
}
