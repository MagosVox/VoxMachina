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

// MIRROR: copied from audio/source/SeekablePcmSource.kt per charter.H1.
// Diff on DSP/transport changes.
// HERETICAL DELTA: extends heretical.source.PcmFloatSource.
package com.voxmachinaaudio.player.heretical.source

/**
 * Extension of [PcmFloatSource] that supports seeking to a frame position.
 *
 * Not all sources are seekable. File-backed decoders (FLAC via libFLAC,
 * all other formats via FFmpeg) implement this to support user-initiated seek.
 */
interface SeekablePcmSource : PcmFloatSource {

    /**
     * Seek to the given frame position. After this call, subsequent
     * [readInterleaved] calls deliver data from the new position.
     *
     * The caller is responsible for flushing any intermediate buffers
     * (e.g., [PcmFloatBuffer]) before calling this method.
     *
     * @param framePosition Target frame position (0-based).
     */
    fun seekTo(framePosition: Long)
}
