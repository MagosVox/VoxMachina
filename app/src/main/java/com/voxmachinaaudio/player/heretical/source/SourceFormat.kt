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

// MIRROR: copied from audio/source/SourceFormat.kt per charter.H1.
// Diff on DSP/transport changes.
// HERETICAL DELTA: imports heretical.transform.ChannelLayout, heretical.source.SourceEncoding.
package com.voxmachinaaudio.player.heretical.source

import com.voxmachinaaudio.player.heretical.transform.ChannelLayout

/**
 * Immutable descriptor for source-side truth.
 *
 * Keeps decoded sources explicit and legible. The session derives its contracts
 * from this; this describes what the source claims to produce.
 *
 * ## Channel layout truth
 *
 * [channelLayout] is `null` when the decode path cannot determine layout
 * (which is the common case). A `null` value is an honest representation of
 * absent platform truth, not a missing field. Layout inference from
 * [channelCount] occurs downstream in policy and transformation layers
 * via [ChannelLayout.inferFromChannelCount].
 */
data class SourceFormat(
    val sampleRateHz: Int,
    val channelCount: Int,
    val sourceBitDepth: Int,
    val channelLayout: ChannelLayout? = null,
    val description: String = "",
    /** Encoding domain. PCM for all existing sources. DSD for .dsf/.dff files.
     *  Default PCM preserves backward compatibility — no existing constructor call changes. */
    val encoding: SourceEncoding = SourceEncoding.PCM,
    /** DSD rate multiplier (64/128/256/512). Non-null only when [encoding] == DSD. */
    val dsdRateMultiplier: Int? = null,
)
