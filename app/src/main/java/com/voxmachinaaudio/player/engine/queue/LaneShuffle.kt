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

/** What a shuffle arranged by tempo asks of the Android path while that path owns the output. */
internal interface LaneShuffle {
    /** The Android path owns the output and its policy is Heretical. */
    val isLive: Boolean

    /** A song other than the one heard is being written: the next one keeps its place. */
    val isHandOverOpen: Boolean

    /** The queue has been arranged. */
    fun onArranged()
}
