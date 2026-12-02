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

package com.voxmachinaaudio.player.common

/**
 * A decoder source that states why its stream ended. Implemented by the FFmpeg sources of both
 * lanes (file and HTTP, float and integer); it lives in `common/` because the heretical lane may
 * import no `audio.*` type.
 *
 * The native FFmpeg wrapper ends a stream at the first decoded frame whose channel layout, sample
 * format, sample rate or depth differs from the first frame's, and keeps that reason per handle.
 * A source reads it once, on the edge where it becomes exhausted, and clears it on a successful
 * seek. Session owners read [endedAtShapeChange] when a track completes, to raise the
 * decode-failure notice once while the track completes as at its natural end.
 */
interface DecodeEndWitness {
    /** True while the source is exhausted because its stream ended at a change of shape. */
    val endedAtShapeChange: Boolean
}
