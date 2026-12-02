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

package com.voxmachinaaudio.player.audio.device

/**
 * How the engine should behave when issuing SET_CUR
 * to configure the clock source sample rate.
 *
 * Device firmware varies significantly in SET_CUR handling.
 * The legacy engine documented that issuing SET_CUR on some
 * devices corrupts firmware state and causes static output.
 *
 * Unknown devices default to OPTIONAL — SET_CUR is attempted
 * but the session proceeds regardless of success or STALL.
 * Devices that misbehave on SET_CUR earn a registry entry
 * with SKIP.
 */
enum class SetCurBehavior {
    /** Device requires SET_CUR — will not configure without it. */
    REQUIRED,

    /** Device accepts SET_CUR but does not require it. */
    OPTIONAL,

    /**
     * Do not issue SET_CUR to this device.
     * Reserved for devices confirmed to misbehave when SET_CUR is issued
     * (firmware corruption, static output, etc.). Requires explicit registry entry.
     * Unknown devices use [OPTIONAL], not SKIP.
     */
    SKIP,
}
