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

import com.voxmachinaaudio.player.audio.GeneratedToneSource
import com.voxmachinaaudio.player.audio.PcmFloatSource

/**
 * Centralized source creation so higher layers do not hardcode
 * source assembly.
 */
object PcmSourceFactory {

    fun createTone(
        sampleRateHz: Int,
        channelCount: Int,
        frequencyHz: Double = 440.0,
        amplitude: Float = 0.5f,
    ): PcmFloatSource {
        return GeneratedToneSource(
            sampleRateHz = sampleRateHz,
            channelCount = channelCount,
            frequencyHz = frequencyHz,
            amplitude = amplitude,
        )
    }

    /**
     * Create a buffered source backed by a ring buffer.
     *
     * The caller receives both the [BufferedPcmFloatSource] (for the session)
     * and the underlying [PcmFloatBuffer] (for the producer to write into).
     *
     * @param format Source-side format truth.
     * @param capacityFrames Buffer capacity in frames. Defaults to 1 second
     *   at the given sample rate.
     */
    fun createBuffered(
        format: SourceFormat,
        capacityFrames: Int = format.sampleRateHz,
    ): BufferedPcmFloatSource {
        val buffer = PcmFloatBuffer(
            channelCount = format.channelCount,
            capacityFrames = capacityFrames,
        )
        return BufferedPcmFloatSource(format = format, buffer = buffer)
    }

    /**
     * Create a matched producer/source pair backed by the same buffer.
     *
     * Returns a [BufferedPcmEndpoint] containing the producer (for the
     * decoder to write into) and the source (for the session to read from),
     * guaranteed to share identical format and buffer.
     *
     * @param format Source-side format truth.
     * @param capacityFrames Buffer capacity in frames. Defaults to 1 second
     *   at the given sample rate.
     */
    fun createBufferedEndpoint(
        format: SourceFormat,
        capacityFrames: Int = format.sampleRateHz,
    ): BufferedPcmEndpoint {
        val buffer = PcmFloatBuffer(
            channelCount = format.channelCount,
            capacityFrames = capacityFrames,
        )
        val source = BufferedPcmFloatSource(format = format, buffer = buffer)
        val producer = BufferedPcmFloatProducer(sourceFormat = format, buffer = buffer)
        return BufferedPcmEndpoint(
            producer = producer,
            source = source,
            format = format,
        )
    }
}
