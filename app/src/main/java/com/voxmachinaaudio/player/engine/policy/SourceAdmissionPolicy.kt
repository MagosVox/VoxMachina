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

package com.voxmachinaaudio.player.engine.policy

import com.voxmachinaaudio.player.audio.NativeResamplerBridge
import com.voxmachinaaudio.player.audio.source.SourceFormat
import com.voxmachinaaudio.player.audio.transform.ChannelLayout
import com.voxmachinaaudio.player.audio.transform.DownmixSupport
import com.voxmachinaaudio.player.audio.transform.ResamplePlan
import com.voxmachinaaudio.player.audio.transform.ResamplerBuildRefusedException

/**
 * Evaluates whether a decoded source is admissible to the conservative
 * packed-24 session path.
 *
 * Pure policy. No I/O. No decode. No transport.
 *
 * Evaluates four dimensions independently:
 * 1. Channel count — stereo match, mono duplication, multichannel downmix
 * 2. Sample rate — exact match or resampling required
 * 3. PCM encoding — bit depth indicates normalizable encoding
 * 4. Channel layout — interleaved assumption stated explicitly
 *
 * Results are composed: any rejection dominates; otherwise transformations
 * are collected; otherwise the source is admitted.
 */
object SourceAdmissionPolicy {

    /**
     * Evaluate a source format against the session's target capabilities.
     *
     * @param sourceFormat The decoded source's format truth.
     * @param targetSampleRateHz The session's target sample rate.
     * @param targetChannelCount The session's target channel count.
     * @param filterMode The SESSION's current resampler filter mode: the ceiling is asked under the mode the build
     *   will use (BRICKWALL's working set is about twice MATHEMATICAL's), so every door passes the live mode.
     * @param foldToMonoAdmitted Wide only: the target is the Wide mono wire of a DAC with no stereo
     *   alternate, so a 2ch source is admitted with [TransformationRequirement.FOLD_TO_MONO] and a 3.0 / 5.1 source with
     *   [TransformationRequirement.DOWNMIX_TO_STEREO] then FOLD_TO_MONO (4ch / 8ch stay UNSUPPORTED_CHANNEL_LAYOUT). Every
     *   door passes `wideStereoConformApplies(policy)`; false (every other policy) leaves admission as it always was.
     * @return An explicit, reasoned admission result. The ceiling is asked at the larger of the source and target
     *   channel counts: deliberately conservative against the channel count the build will actually use (the
     *   transformed source's), so a pair is never admitted that the build would then refuse.
     *   A ceiling refusal carries its typed [ResamplerBuildRefusedException] ([SourceAdmissionResult.Rejected.resamplerRefusal]).
     */
    fun evaluate(
        sourceFormat: SourceFormat,
        targetSampleRateHz: Int,
        targetChannelCount: Int,
        filterMode: com.voxmachinaaudio.player.audio.transform.ResamplerFilterMode =
            com.voxmachinaaudio.player.audio.transform.ResamplerFilterMode.MATHEMATICAL,
        foldToMonoAdmitted: Boolean = false,
        resamplerCeilingExceeded: (sourceRate: Int, targetRate: Int, channels: Int, nativeMode: Int) -> Boolean =
            ::nativeResamplerCeilingExceeded,
        resamplerBuildable: (sourceRate: Int, targetRate: Int, channels: Int, nativeMode: Int) -> Boolean =
            ::nativeResamplerBuildable,
    ): SourceAdmissionResult {
        val acceptReasons = mutableListOf<AdmissionReason>()
        val rejectReasons = mutableListOf<AdmissionReason>()
        val transformReasons = mutableListOf<AdmissionReason>()
        val transformRequirements = mutableListOf<TransformationRequirement>()
        var resamplePlan: ResamplePlan? = null

        evaluateChannelCount(
            sourceFormat.channelCount, targetChannelCount,
            acceptReasons, rejectReasons, transformReasons, transformRequirements,
            foldToMonoAdmitted,
        )

        resamplePlan = evaluateSampleRate(
            sourceFormat.sampleRateHz, targetSampleRateHz,
            acceptReasons, rejectReasons, transformReasons, transformRequirements,
            filterMode,
            maxOf(sourceFormat.channelCount, targetChannelCount),
            resamplerCeilingExceeded,
            resamplerBuildable,
        )

        evaluatePcmEncoding(
            sourceFormat.sourceBitDepth,
            acceptReasons, rejectReasons,
        )

        acceptReasons.add(AdmissionReason.INTERLEAVED_LAYOUT_ASSUMED)

        return when {
            rejectReasons.isNotEmpty() -> SourceAdmissionResult.Rejected(
                reasons = rejectReasons,
                resamplerRefusal = when {
                    AdmissionReason.RESAMPLER_MEMORY_CEILING in rejectReasons -> ResamplerBuildRefusedException(
                        AdmissionReason.RESAMPLER_MEMORY_CEILING, sourceFormat.sampleRateHz, targetSampleRateHz,
                    )
                    AdmissionReason.RESAMPLER_BUILD_FAILED in rejectReasons -> ResamplerBuildRefusedException(
                        AdmissionReason.RESAMPLER_BUILD_FAILED, sourceFormat.sampleRateHz, targetSampleRateHz,
                    )
                    else -> null
                },
            )
            transformRequirements.isNotEmpty() -> SourceAdmissionResult.RequiresTransformation(
                requirements = transformRequirements,
                reasons = transformReasons,
                resamplePlan = resamplePlan,
            )
            else -> SourceAdmissionResult.Admitted(acceptReasons)
        }
    }

    private fun evaluateChannelCount(
        sourceChannels: Int,
        targetChannels: Int,
        acceptReasons: MutableList<AdmissionReason>,
        rejectReasons: MutableList<AdmissionReason>,
        transformReasons: MutableList<AdmissionReason>,
        transformRequirements: MutableList<TransformationRequirement>,
        foldToMonoAdmitted: Boolean,
    ) {
        when {
            sourceChannels == 0 -> {
                rejectReasons.add(AdmissionReason.ZERO_CHANNELS)
            }
            sourceChannels == targetChannels -> {
                // Exact match
                val reason = when (sourceChannels) {
                    1 -> AdmissionReason.MONO_MATCH
                    2 -> AdmissionReason.STEREO_MATCH
                    else -> AdmissionReason.CHANNEL_COUNT_MATCH
                }
                acceptReasons.add(reason)
            }
            // Wide mono wire (no stereo alternate on the DAC): stereo folds; 3.0 / 5.1 downmix then fold.
            foldToMonoAdmitted && targetChannels == 1 && sourceChannels >= 2 -> {
                if (sourceChannels == 2) {
                    transformReasons.add(AdmissionReason.STEREO_SOURCE)
                    transformRequirements.add(TransformationRequirement.FOLD_TO_MONO)
                } else {
                    val layout = ChannelLayout.inferFromChannelCount(sourceChannels)
                    if (layout != null && DownmixSupport.isDownmixSupported(layout)) {
                        transformReasons.add(AdmissionReason.MULTICHANNEL_SOURCE)
                        transformRequirements.add(TransformationRequirement.DOWNMIX_TO_STEREO)
                        transformRequirements.add(TransformationRequirement.FOLD_TO_MONO)
                    } else {
                        rejectReasons.add(AdmissionReason.UNSUPPORTED_CHANNEL_LAYOUT)
                    }
                }
            }
            sourceChannels == 1 && targetChannels == 2 -> {
                transformReasons.add(AdmissionReason.MONO_SOURCE)
                transformRequirements.add(TransformationRequirement.DUPLICATE_MONO_TO_STEREO)
            }
            sourceChannels > targetChannels -> {
                val layout = ChannelLayout.inferFromChannelCount(sourceChannels)
                if (layout != null && DownmixSupport.isDownmixSupported(layout)) {
                    transformReasons.add(AdmissionReason.MULTICHANNEL_SOURCE)
                    transformRequirements.add(TransformationRequirement.DOWNMIX_TO_STEREO)
                } else {
                    rejectReasons.add(AdmissionReason.UNSUPPORTED_CHANNEL_LAYOUT)
                }
            }
            else -> {
                // sourceChannels < targetChannels and not the mono→stereo case
                // (e.g. mono source to >2 target, or other mismatch)
                rejectReasons.add(AdmissionReason.INSUFFICIENT_CHANNELS)
            }
        }
    }

    private fun evaluateSampleRate(
        sourceRate: Int,
        targetRate: Int,
        acceptReasons: MutableList<AdmissionReason>,
        rejectReasons: MutableList<AdmissionReason>,
        transformReasons: MutableList<AdmissionReason>,
        transformRequirements: MutableList<TransformationRequirement>,
        filterMode: com.voxmachinaaudio.player.audio.transform.ResamplerFilterMode,
        channels: Int,
        resamplerCeilingExceeded: (Int, Int, Int, Int) -> Boolean,
        resamplerBuildable: (Int, Int, Int, Int) -> Boolean,
    ): com.voxmachinaaudio.player.audio.transform.ResamplePlan? {
        return when {
            sourceRate == 0 -> {
                rejectReasons.add(AdmissionReason.ZERO_SAMPLE_RATE)
                null
            }
            sourceRate == targetRate -> {
                acceptReasons.add(AdmissionReason.SAMPLE_RATE_MATCH)
                null
            }
            // A description whose status is neither ok nor the memory ceiling (status 1: invalid arguments, such as more than 32
            // channels; 4 / 6: build failures) is a TYPED refusal here, not an admission to be caught by the create backstop.
            !resamplerBuildable(sourceRate, targetRate, channels, filterMode.nativeValue) -> {
                rejectReasons.add(AdmissionReason.RESAMPLER_BUILD_FAILED)
                null
            }
            // The memory ceiling is the SOLE refusal ground of MEMORY: refused here, at
            // admission, before any handle exists (charter I.2). Maps to E23 SKIP_UNSUPPORTED. FIT-FIRST: a stored
            // mode must not make a track unplayable, so when the preference exceeds the ceiling for this pair and
            // MATHEMATICAL fits, the track is ADMITTED under MATHEMATICAL (the wrapper builds it the same way and the
            // engine publishes the divergence: tell, do not skip). Refused only when neither the preference nor MATHEMATICAL fits the pair.
            resamplerCeilingExceeded(sourceRate, targetRate, channels, filterMode.nativeValue) -> {
                val safe = com.voxmachinaaudio.player.audio.transform.ResamplerFilterMode.MATHEMATICAL
                if (filterMode != safe && !resamplerCeilingExceeded(sourceRate, targetRate, channels, safe.nativeValue)) {
                    transformReasons.add(AdmissionReason.SAMPLE_RATE_MISMATCH)
                    transformRequirements.add(TransformationRequirement.RESAMPLE)
                    com.voxmachinaaudio.player.audio.transform.ResamplePlan(
                        sourceRateHz = sourceRate, targetRateHz = targetRate, filterMode = safe,
                    )
                } else {
                    rejectReasons.add(AdmissionReason.RESAMPLER_MEMORY_CEILING)
                    null
                }
            }
            else -> {
                transformReasons.add(AdmissionReason.SAMPLE_RATE_MISMATCH)
                transformRequirements.add(TransformationRequirement.RESAMPLE)
                com.voxmachinaaudio.player.audio.transform.ResamplePlan(
                    sourceRateHz = sourceRate, targetRateHz = targetRate, filterMode = filterMode,
                )
            }
        }
    }

    private fun evaluatePcmEncoding(
        sourceBitDepth: Int,
        acceptReasons: MutableList<AdmissionReason>,
        rejectReasons: MutableList<AdmissionReason>,
    ) {
        when (sourceBitDepth) {
            16, 24, 32 -> {
                acceptReasons.add(AdmissionReason.PCM_ENCODING_SUPPORTED)
            }
            else -> {
                rejectReasons.add(AdmissionReason.UNSUPPORTED_BIT_DEPTH)
            }
        }
    }
}

/**
 * The default build probe: false when the handle-less `describe` answers a status other than 0 or the memory ceiling (a typed
 * build refusal). A null description (an unknown layout, logged loudly by the bridge) or a host without the native library keeps
 * today's behaviour: admitted, with the create backstop behind it.
 */
internal fun nativeResamplerBuildable(sourceRate: Int, targetRate: Int, channels: Int, nativeMode: Int): Boolean =
    try {
        NativeResamplerBridge.describe(sourceRate, targetRate, nativeMode, channels)
            ?.let { it.status == 0 || it.status == NativeResamplerBridge.STATUS_MEMORY_CEILING } ?: true
    } catch (_: LinkageError) {
        true
    }

/**
 * The default ceiling probe: the native handle-less `describe` (no handle is created, no filter table allocated)
 * DESCRIBED at the real [channels] (its working set is already at that count: nothing is added per channel; status 2 folds in the minimum-phase peak-build rule)
 * and read against the per-handle ceiling. A host without the native library answers "not exceeded".
 */
internal fun nativeResamplerCeilingExceeded(sourceRate: Int, targetRate: Int, channels: Int, nativeMode: Int): Boolean =
    try {
        NativeResamplerBridge.describe(sourceRate, targetRate, nativeMode, channels)?.exceedsCeiling() ?: false
    } catch (_: LinkageError) {
        false
    }
