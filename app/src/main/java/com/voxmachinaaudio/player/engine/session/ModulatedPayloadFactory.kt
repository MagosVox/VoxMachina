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

package com.voxmachinaaudio.player.engine.session

import com.voxmachinaaudio.player.audio.PcmFloatSource
import com.voxmachinaaudio.player.audio.decode.FfmpegPcmSource
import com.voxmachinaaudio.player.audio.decode.FlacPcmSource
import com.voxmachinaaudio.player.audio.dsd.DsdModulatorBridge
import com.voxmachinaaudio.player.audio.dsd.DsdModulatorFactory
import com.voxmachinaaudio.player.audio.dsd.DsdRate
import com.voxmachinaaudio.player.audio.dsd.ModulatedStreamSpec
import com.voxmachinaaudio.player.audio.dsd.ModulatingDsdByteReader
import com.voxmachinaaudio.player.audio.source.BufferedSourcePipeline
import com.voxmachinaaudio.player.audio.source.SeekablePcmSource
import com.voxmachinaaudio.player.audio.transform.TransformationFactory
import com.voxmachinaaudio.player.engine.regime.TrackRejectionReason

/**
 * The ONE construction of a [SessionPayload.ModulatedPayload]:
 * shared by the cold start ([SessionCreationDispatcher]) and the prewarm builder
 * (`QueueEventBridge.buildPipelineForPrewarm`), so a prewarmed modulated track and a cold-started
 * one cannot differ in how their decoder, channel conform and reader are assembled.
 *
 * DECODER OWNERSHIP. The orchestrator's prepared [BufferedSourcePipeline.Pipeline] has its decoder
 * open and its producer thread NEVER STARTED (the modulated family does not use the float ring).
 * [build] takes that pipeline's `upstream` decoder over: the reader owns it from here and closes it
 * on release. The orchestrator's own `cleanup()` closes only the (unstarted) ring's consumer end,
 * never the decoder, so the decoder has exactly one owner. A pipeline whose producer has already
 * started is refused: its `finally` would close the decoder under the reader.
 */
/**
 * The decoder opened at a sample rate other than the one the track was classified at. Typed so the launch refuses the TRACK on the creed's source-rate reason
 * ([reason], the same one the classifier raises) and moves on, instead of an untyped native refusal
 * halting the queue.
 */
internal class ModulatedSourceRateRefused(
    val probedRateHz: Int,
    val decoderRateHz: Int,
    val reason: TrackRejectionReason = TrackRejectionReason.MODULATED_DSD_SOURCE_RATE_FAMILY,
) : IllegalStateException(
    "Modulated payload: the decoder runs at ${decoderRateHz}Hz but the track was classified at ${probedRateHz}Hz",
)

internal object ModulatedPayloadFactory {

    /**
     * Builds the payload from [pipeline]'s decoder.
     *
     * @param target the DSD rate to modulate to.
     * @param expectedSourceRateHz the source rate the track was PROBED and classified at. The decoder's
     *   own rate must equal it: the classifier admitted this track for THAT rate, and the unit is built
     *   for the decoder's. A disagreement is refused TYPED ([ModulatedSourceRateRefused], reason
     *   [TrackRejectionReason.MODULATED_DSD_SOURCE_RATE_FAMILY]) before any unit is created, never as an
     *   untyped `DsdModulatorRefusedException` out of the native describe.
     * @throws IllegalStateException when the producer was started, or the decoder is not seekable.
     * @throws ModulatedSourceRateRefused when the decoder's rate is not the classified rate.
     *   On any failure the decoder is closed here: the caller never holds a half-built payload.
     */
    fun build(
        pipeline: BufferedSourcePipeline.Pipeline,
        target: DsdRate,
        expectedSourceRateHz: Int,
        modulatorFactory: DsdModulatorFactory = DsdModulatorFactory.Native,
        describe: (sourceRateHz: Int, targetRateHz: Int) -> DsdModulatorBridge.Description =
            DsdModulatorBridge.Companion::describe,
    ): SessionPayload.ModulatedPayload {
        val upstream = pipeline.upstream
        var reader: ModulatingDsdByteReader? = null
        try {
            check(pipeline.producerThread.state == Thread.State.NEW) {
                "Modulated payload requires a never-started pipeline: its producer would close the decoder under the reader"
            }
            val decoder = upstream as? SeekablePcmSource
                ?: throw IllegalStateException("Modulated payload requires a seekable decoder, got ${upstream::class.simpleName}")
            if (decoder.sampleRateHz != expectedSourceRateHz) {
                throw ModulatedSourceRateRefused(
                    probedRateHz = expectedSourceRateHz,
                    decoderRateHz = decoder.sampleRateHz,
                )
            }
            val feed = TransformationFactory.conformChannelsToStereo(decoder)
            val spec = ModulatedStreamSpec.of(
                sourceRateHz = decoder.sampleRateHz,
                target = target,
                describe = describe,
            )
            reader = ModulatingDsdByteReader(
                decoder = decoder,
                target = target,
                feed = feed,
                modulatorFactory = modulatorFactory,
            )
            return SessionPayload.ModulatedPayload(reader = reader, spec = spec)
        } catch (e: Throwable) {
            // The reader (when built) owns the decoder and closes it; otherwise close it directly.
            // Both are idempotent.
            try { reader?.close() } catch (_: Throwable) { /* idempotent */ }
            try { upstream.close() } catch (_: Throwable) { /* idempotent */ }
            throw e
        }
    }

    /**
     * The DSD rate a modulated session's wire carries, derived from its transport [spec]: the packed
     * rate times 8 bits times the subslot size, matched to a [DsdRate]; null when it names none. It
     * DELEGATES to [com.voxmachinaaudio.player.audio.dsd.DsdCapabilityScanner.nativeDsdRateOf], the
     * one inverse of `packedRateHz` that the scanner also credits rates through, so the cold start
     * (`SessionCreationDispatcher.buildModulated`), the drain-swap door (`QueueEventBridge`) and the
     * scanner cannot read a wire differently.
     */
    fun wireRateOf(spec: com.voxmachinaaudio.player.audio.StreamSpec): DsdRate? =
        com.voxmachinaaudio.player.audio.dsd.DsdCapabilityScanner.nativeDsdRateOf(spec.sampleRateHz, spec.subslotSize)

    /**
     * True when a prewarmed [payload] may be ADOPTED by a launch whose wire resolved to [target]: the
     * payload's baked rate IS the launch's rate. A Ready prewarm outlives a rate change (the swap
     * cancel clears only STAGED swaps), and a step-down re-enters creation at a lower effective rate
     * over the same Ready payload; adopting a payload baked at the old rate would put a reader
     * emitting one DSD density under a wire of another.
     */
    fun adoptable(payload: SessionPayload.ModulatedPayload, target: DsdRate): Boolean =
        payload.spec.target == target

    /**
     * The adoption gate: returns [payload] when it [adoptable]s at [target], else CLOSES it (the
     * reader, and through it the decoder and the unit; idempotent, so the installer's later release
     * of the same claimed payload is a no-op) and returns null - the caller then cold-builds at the
     * right rate. Never throws on a rate mismatch.
     */
    fun adoptOrClose(payload: SessionPayload.ModulatedPayload, target: DsdRate): SessionPayload.ModulatedPayload? =
        if (adoptable(payload, target)) {
            payload
        } else {
            payload.close()
            null
        }

    /**
     * Total source frames of the decoder behind [upstream], or [fallback] when the decoder does not
     * report one (the same two decoders and the same fallback the float arms read).
     */
    fun totalSourceFrames(upstream: PcmFloatSource, fallback: Long): Long = when (upstream) {
        is FlacPcmSource -> upstream.totalSamples
        // A decoder that states no length (raw TrueHD/MLP, raw DTS-HD MA/HRA) yields to the
        // carried stored target.
        is FfmpegPcmSource -> upstream.totalFrames.takeIf { it > 0 } ?: fallback
        else -> fallback
    }

    /**
     * The track's length in packed transport frames: the source's total frames re-expressed at the
     * packed wire rate, multiply-first in Long (see `ModulatedTimeline`). The session's
     * `targetFrames` and the drain-swap's duration both come from here.
     */
    fun packedTargetFrames(spec: ModulatedStreamSpec, sourceFrames: Long, packedRateHz: Long): Long =
        spec.packedFramesFor(sourceFrames, packedRateHz)
}
