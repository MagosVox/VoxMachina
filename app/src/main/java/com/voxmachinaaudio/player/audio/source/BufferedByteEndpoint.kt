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
 * Matched producer/source pair backed by the same [PcmByteBuffer].
 *
 * Parallel to [BufferedPcmEndpoint] for the integer bypass pipeline.
 * Ensures both sides share identical format and buffer.
 */
data class BufferedByteEndpoint(
    val producer: PcmByteProducer,
    val source: BufferedPcmByteSource,
    val format: SourceFormat,
)
