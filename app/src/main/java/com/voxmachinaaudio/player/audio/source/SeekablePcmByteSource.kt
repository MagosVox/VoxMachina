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

package com.voxmachinaaudio.player.audio.source

/**
 * Extension of [PcmByteSource] that supports seeking to a frame position.
 *
 * Parallel to [SeekablePcmSource] for the integer bypass pipeline.
 * File-backed integer decoders (FLAC, eligible FFmpeg formats) implement this.
 */
interface SeekablePcmByteSource : PcmByteSource {

    /**
     * Seek to the given frame position. After this call, subsequent
     * [readBytes] calls deliver data from the new position.
     *
     * The caller is responsible for flushing any intermediate buffers
     * (e.g., [PcmByteBuffer]) before calling this method.
     *
     * @param framePosition Target frame position (0-based).
     */
    fun seekTo(framePosition: Long)
}
