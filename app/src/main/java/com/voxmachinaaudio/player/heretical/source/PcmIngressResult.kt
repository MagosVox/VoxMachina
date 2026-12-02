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

// MIRROR: copied from audio/source/PcmIngressResult.kt per charter.H1.
// Diff on DSP/transport changes.
package com.voxmachinaaudio.player.heretical.source

/**
 * Explicit result semantics for buffer producer/consumer operations.
 *
 * Distinguishes between partial success, fullness, exhaustion, and closure
 * so that higher layers can react precisely.
 */
sealed class PcmIngressResult {

    /** [frames] were successfully transferred. */
    data class Wrote(val frames: Int) : PcmIngressResult()

    /** [frames] were successfully read. */
    data class Read(val frames: Int) : PcmIngressResult()

    /** The buffer has no space for the requested write. */
    data object BufferFull : PcmIngressResult()

    /** The producer has signalled that no more data will arrive. */
    data object EndOfStream : PcmIngressResult()

    /** The buffer or source has been closed / aborted. */
    data object Closed : PcmIngressResult()
}
