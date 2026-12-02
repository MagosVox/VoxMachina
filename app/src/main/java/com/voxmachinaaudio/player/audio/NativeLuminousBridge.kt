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

package com.voxmachinaaudio.player.audio

import java.nio.ByteBuffer

/**
 * The READER's JNI bridge to the Luminous ring (native
 * `luminous_ring.h`). The producer side of the heretical lanes is `heretical.native.NativeLuminousBridge`
 * (heretical code imports no `audio.*`); the USB ISO worker taps the ring natively.
 *
 * Library load is delegated to [UsbIsoJniBridge.ensureLoaded] -- the same .so as the transport, EQ and resampler.
 *
 * Threading: [nativeCopySince] is called once per UI frame from one thread. It is the seqlock read in C++ (Kotlin
 * has no acquire semantics on a `ByteBuffer` at minSdk 29) and renews the producer's 500 ms lease.
 */
internal object NativeLuminousBridge {

    fun ensureLoaded() = UsbIsoJniBridge.ensureLoaded()

    /**
     * Copy every readable entry at or after [seq] into [buffer] (a direct buffer, LITTLE_ENDIAN), preceded by the
     * 128-byte header (layout: `audio.luminous.LuminousRingFormat`). Returns the number of entries copied, or -1
     * when [buffer] cannot hold the header (or is not direct).
     */
    @JvmStatic
    external fun nativeCopySince(seq: Long, buffer: ByteBuffer): Int
}
