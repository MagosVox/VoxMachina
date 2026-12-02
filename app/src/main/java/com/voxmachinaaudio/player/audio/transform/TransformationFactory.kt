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

package com.voxmachinaaudio.player.audio.transform

import com.voxmachinaaudio.player.audio.PcmFloatSource
import com.voxmachinaaudio.player.common.FidelityPolicy
import com.voxmachinaaudio.player.engine.policy.SourceAdmissionResult
import com.voxmachinaaudio.player.engine.policy.TransformationRequirement

/**
 * Whether the session's float sources are conformed to the Wide stereo pair before the swappable: only under
 * [FidelityPolicy.WIDE]. The one decision every Wide source site reads (pure, so it is JVM-pinnable).
 */
internal fun wideStereoConformApplies(policy: FidelityPolicy): Boolean = policy == FidelityPolicy.WIDE

/**
 * The source beneath every channel-conform wrapper ([MonoToStereoPcmSource], [MultichannelToStereoPcmSource],
 * [StereoToMonoPcmSource], nested to any depth: a 5.1 source folded to mono is a StereoToMono over a Multichannel), or
 * the receiver itself when it is none of them. The one unwrap every consumer that must reach the buffered source beneath
 * a conformed source reads (`SwappablePcmSource.clearBufferEos`, `FloatPayloadAssembler.clearExhaustion`).
 */
internal fun PcmFloatSource.unwrapConformWrappers(): PcmFloatSource {
    var current = this
    while (true) {
        current = when (current) {
            is MonoToStereoPcmSource -> current.upstream
            is MultichannelToStereoPcmSource -> current.upstream
            is StereoToMonoPcmSource -> current.upstream
            else -> return current
        }
    }
}

/**
 * Centralized assembly of transformation sources based on
 * [SourceAdmissionResult].
 *
 * Applies the required transformations to make a source admissible,
 * or throws if the source is rejected or requires a transformation
 * that is not yet implemented.
 *
 * Currently supports:
 * - [TransformationRequirement.DUPLICATE_MONO_TO_STEREO]
 * - [TransformationRequirement.DOWNMIX_TO_STEREO]
 * - [TransformationRequirement.FOLD_TO_MONO] (the Wide mono wire, admission-gated)
 * - [TransformationRequirement.RESAMPLE]
 */
object TransformationFactory {

    /**
     * Apply transformations if needed based on the admission result.
     *
     * @param source The source to potentially transform.
     * @param admissionResult The admission policy result for this source.
     * @return The source unchanged (if admitted) or wrapped in the
     *   required transformation(s).
     * @throws IllegalArgumentException if the source is rejected or
     *   requires a transformation that is not yet implemented.
     */
    fun applyIfNeeded(
        source: PcmFloatSource,
        admissionResult: SourceAdmissionResult,
    ): PcmFloatSource = when (admissionResult) {
        is SourceAdmissionResult.Admitted -> source

        is SourceAdmissionResult.Rejected -> {
            // A resampler refusal is typed (E23 at the dispatcher), never a plain argument error.
            admissionResult.resamplerRefusal?.let { throw it }
            val reasons = admissionResult.reasons.joinToString { it.message }
            throw IllegalArgumentException(
                "Source rejected by admission policy: [$reasons]"
            )
        }

        is SourceAdmissionResult.RequiresTransformation -> {
            applyTransformations(source, admissionResult)
        }
    }

    /**
     * Phase-0 channel conform to stereo for the modulated session family:
     * mono is fanned out, 3.0 / 5.1 are downmixed, stereo passes through. The modulated
     * family has no admission result (its classifier already refused what cannot be conformed), so
     * this is the same two sources [applyTransformations] builds for the same two requirements,
     * selected by channel count. The downmix is built with `clampToUnity = false`: the modulator is the
     * one place that clamps and COUNTS (in the diagnostics), so nothing may clamp before it.
     *
     * @throws IllegalArgumentException when the channel count has no lawful stereo conform.
     */
    fun conformChannelsToStereo(source: PcmFloatSource): PcmFloatSource = when (val channels = source.channelCount) {
        2 -> source
        1 -> MonoToStereoPcmSource(source)
        else -> {
            downmixToStereo(source, clampToUnity = false)
        }
    }

    /**
     * The Wide channel conform for ONE source, applied before the source reaches the session's swappable:
     * the source is conformed to the Wide wire, [wireChannels] wide.
     *
     * - wire 2 (a DAC with a stereo alternate): stereo passes through, mono is fanned out, 3.0 / 5.1 are
     *   downmixed with the fixed per-layout NORM gain ([MultichannelToStereoPcmSource]'s `fixedNormalize`) and
     *   the default counted clamp as the guard.
     * - wire 1 (a DAC with no stereo alternate): mono passes through, stereo
     *   is folded by [StereoToMonoPcmSource], 3.0 / 5.1 are downmixed as above and then folded.
     *
     * Under Wide a 1ch, 2ch, 3.0 and 5.1 track are ONE render regime, so a drain-swap or an immediate cut can
     * change the source's shape; conforming each source means the swappable only ever sees the one shape.
     * Sibling of [conformChannelsToStereo] (the modulated family's, which clamps nothing).
     *
     * Callers reach it only after the classifier admitted the track; and they reach it through
     * [conformSwapSource], the one entry that also reads [wideStereoConformApplies].
     *
     * @throws IllegalArgumentException when the channel count has no lawful conform to [wireChannels].
     */
    fun conformToWidePair(source: PcmFloatSource, wireChannels: Int): PcmFloatSource {
        require(wireChannels == 1 || wireChannels == 2) { "Wide wire is 1 or 2 channels, got $wireChannels" }
        val stereo = when (val channels = source.channelCount) {
            2 -> source
            1 -> if (wireChannels == 1) return source else MonoToStereoPcmSource(source)
            else -> {
                downmixToStereo(source, fixedNormalize = true)
            }
        }
        return if (wireChannels == 1) StereoToMonoPcmSource(stereo) else stereo
    }

    /**
     * The one entry every Wide float-source site calls: the source conformed per [policy] to the [wireChannels]
     * wire (the classified selection's channel count), or unchanged when [wideStereoConformApplies] says the
     * policy does not conform. Keeps the wire shape in one place.
     */
    fun conformSwapSource(source: PcmFloatSource, policy: FidelityPolicy, wireChannels: Int): PcmFloatSource =
        if (wideStereoConformApplies(policy)) conformToWidePair(source, wireChannels) else source

    /**
     * The phase-0 stages [conformToWidePair] builds for a source of [channelCount] channels at a [wireChannels]
     * wire, named as the admission policy names them, so the readout (`RenderTruth.PcmRender.channelTransforms`)
     * describes the CURRENT track after a swap. Empty when nothing is applied.
     */
    fun wideConformStages(channelCount: Int, wireChannels: Int): List<TransformationRequirement> = buildList {
        if (wireChannels == 1) {
            if (channelCount > 2) add(TransformationRequirement.DOWNMIX_TO_STEREO)
            if (channelCount >= 2) add(TransformationRequirement.FOLD_TO_MONO)
        } else {
            if (channelCount == 1) add(TransformationRequirement.DUPLICATE_MONO_TO_STEREO)
            if (channelCount > 2) add(TransformationRequirement.DOWNMIX_TO_STEREO)
        }
    }

    /**
     * The one multichannel-to-stereo downmix build: infers the layout from [source]'s channel count, refuses an
     * unsupported layout with the typed reason, and wraps it in [MultichannelToStereoPcmSource].
     *
     * @throws IllegalArgumentException when the channel count has no lawful downmix.
     */
    private fun downmixToStereo(
        source: PcmFloatSource,
        clampToUnity: Boolean = true,
        fixedNormalize: Boolean = false,
    ): PcmFloatSource {
        val layout = ChannelLayout.inferFromChannelCount(source.channelCount)
            ?: throw IllegalArgumentException(DownmixSupport.unsupportedReasonForCount(source.channelCount))
        if (!DownmixSupport.isDownmixSupported(layout)) {
            throw IllegalArgumentException(DownmixSupport.unsupportedReason(layout))
        }
        return MultichannelToStereoPcmSource(source, layout, clampToUnity = clampToUnity, fixedNormalize = fixedNormalize)
    }

    private fun applyTransformations(
        source: PcmFloatSource,
        result: SourceAdmissionResult.RequiresTransformation,
    ): PcmFloatSource {
        // Enforce transform execution order by phase classification:
        //   phase 0 = channel-shape (mono→stereo, downmix)
        //   phase 1 = rate-shape (resample)
        //   phase 2 = modulation (PCM_TO_DSD_MODULATION - no builder here; the session family's source)
        // sortedBy is stable: equal-phase requirements preserve relative order.
        // This is law — correct behavior does not depend on caller list ordering.
        val ordered = result.requirements.sortedBy { it.phase }
        var current = source

        for (requirement in ordered) {
            current = when (requirement) {
                TransformationRequirement.DUPLICATE_MONO_TO_STEREO -> {
                    MonoToStereoPcmSource(current)
                }
                TransformationRequirement.DOWNMIX_TO_STEREO -> downmixToStereo(current)
                TransformationRequirement.FOLD_TO_MONO -> StereoToMonoPcmSource(current)
                TransformationRequirement.RESAMPLE -> {
                    val plan = result.resamplePlan
                        ?: throw IllegalArgumentException(
                            "RESAMPLE requirement without ResamplePlan"
                        )
                    // The one resampler: the native cascade.
                    NativeResamplingPcmSource(current, plan)
                }
                else -> {
                    throw IllegalArgumentException(
                        "Transformation not yet implemented: ${requirement.label}"
                    )
                }
            }
        }

        return current
    }
}
