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

package com.voxmachinaaudio.player.doctrine

import com.voxmachinaaudio.player.audio.diagnostics.DecoderPath
import com.voxmachinaaudio.player.audio.diagnostics.DsdTransportMode
import com.voxmachinaaudio.player.audio.diagnostics.RenderFidelity
import com.voxmachinaaudio.player.audio.diagnostics.RenderTruth
import com.voxmachinaaudio.player.audio.diagnostics.SourceMetadata
import com.voxmachinaaudio.player.audio.dsd.DsdRate
import com.voxmachinaaudio.player.audio.source.PipelineDomain
import com.voxmachinaaudio.player.common.CodecClass

/**
 * Render-truth fixtures of the Rite of the Shaped Bit, Gate 2-A tests: a modulated render and its
 * sibling native/DoP renders, built once so the Sanctum, derivation, exporter and census tests agree
 * on what a "modulated render" looks like.
 */
internal object ModulatedRenderFixtures {

    fun source(
        codec: String = "FLAC",
        codecClass: CodecClass = CodecClass.LOSSLESS,
        sampleRateHz: Int = 44_100,
        bitDepth: Int? = 16,
        channelCount: Int = 2,
    ) = SourceMetadata(
        codec = codec,
        codecClass = codecClass,
        sampleRateHz = sampleRateHz,
        bitDepth = bitDepth,
        channelCount = channelCount,
        durationMs = 60_000L,
        decoderPath = DecoderPath.SOFTWARE_FLAC,
        bitrateKbps = null,
    )

    fun wire(rate: DsdRate = DsdRate.DSD256, fidelity: RenderFidelity = RenderFidelity.DSD_MODULATED, domain: PipelineDomain = PipelineDomain.DSD_MODULATED) =
        RenderTruth.DsdRender(
            dsdRateHz = rate.bitRateHz,
            transportMode = DsdTransportMode.NATIVE,
            channelCount = 2,
            outputSampleRateHz = (rate.bitRateHz / 8 / 4).toInt(),
            fidelity = fidelity,
            pipelineDomain = domain,
        )

    fun modulated(
        rate: DsdRate = DsdRate.DSD256,
        source: SourceMetadata = source(),
        headroomDb: Double = -6.02,
        oversampleStage: String = "x64",
        loopOrder: Int = 7,
        leadingDelayTrimmed: Boolean = true,
    ) = RenderTruth.ModulatedDsdRender(
        wire = wire(rate),
        source = source,
        headroomDb = headroomDb,
        oversampleStage = oversampleStage,
        loopOrder = loopOrder,
        leadingDelayTrimmed = leadingDelayTrimmed,
    )

    fun nativeDsd(rate: DsdRate = DsdRate.DSD64) =
        wire(rate, RenderFidelity.BIT_PERFECT, PipelineDomain.DSD_NATIVE)
}
