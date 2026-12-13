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

package com.voxmachinaaudio.player.engine

import com.voxmachinaaudio.player.audio.diagnostics.ClassificationInputSnapshot
import com.voxmachinaaudio.player.audio.diagnostics.DynamicTruthSnapshot
import com.voxmachinaaudio.player.audio.diagnostics.EngineDiagnosticsPublisher
import com.voxmachinaaudio.player.audio.diagnostics.RenderFidelityComputer
import com.voxmachinaaudio.player.engine.dsp.DspChainManager
import com.voxmachinaaudio.player.engine.policy.TransformationRequirement
import com.voxmachinaaudio.player.engine.session.channelTransformStages
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/**
 * Manages the cached [ClassificationInputSnapshot] and its reactive flow.
 * All mutations go through [setActiveClassificationInput] to keep the
 * @Volatile field and the StateFlow in lockstep.
 */
internal class ClassificationTruthManager(
    private val diagnosticsPublisher: EngineDiagnosticsPublisher,
    private val dspChainManager: DspChainManager,
) {
    @Volatile var activeClassificationInput: ClassificationInputSnapshot? = null
        private set

    private val _classificationInputFlow = MutableStateFlow<ClassificationInputSnapshot?>(null)

    /** Reactive surface for [activeClassificationInput]. Null for DSD paths. */
    val classificationInputFlow: StateFlow<ClassificationInputSnapshot?> =
        _classificationInputFlow.asStateFlow()

    /** Serializes read-copy-write sequences. Re-entrant. */
    val lock = Any()

    fun setActiveClassificationInput(next: ClassificationInputSnapshot?) {
        synchronized(lock) {
            activeClassificationInput = next
            _classificationInputFlow.value = next
        }
    }

    /** Apply a single-field dynamic truth mutation (DVC dB, balance, filter mode).
     *  No-op when no session is active. Bumps version and publishes atomically. */
    fun mutateDynamicTruth(
        transform: (DynamicTruthSnapshot) -> DynamicTruthSnapshot,
    ) {
        synchronized(lock) {
            val current = activeClassificationInput ?: return
            setActiveClassificationInput(
                current.copy(
                    dynamic = transform(current.dynamic),
                    version = current.version + 1L,
                )
            )
        }
    }

    /**
     * Live fidelity recompute after DSP hot-swap or T14 commit, under [lock].
     *
     * @param resamplerActive current [HotSwappableResamplerSource.isResamplerActive]
     *   state. Passed from [PlaybackEngine.recomputeLiveFidelity] which reads the
     *   [SessionCreationDispatcher.sessionResampler] AtomicReference-backed field.
     *   Defaults to false.
     * @param channelTransforms the Wide channel stages of the track now playing, published at the
     *   audible boundary (TR6(b) / the T14 post-ack) so the session's structural channel stages, and the tier computed
     *   from them, follow a gapless swap. Null (every other caller, and every non-Wide swap) leaves them as built.
     * @param dsdDecimated Same moment and reason for the DSD-to-PCM decimation stage: whether the track now playing is
     *   a decimated DSD. Null leaves it as built.
     * @param dsdIntermediateRateHz With [dsdDecimated]: the decimated payload's own decoder output rate, the candidate for the
     *   structural intermediate rate. Set exactly as the cold build sets it (SessionFactory: the source rate when it differs
     *   from the output rate, i.e. resampled); null for a PCM payload or when no resample follows the decimator.
     */
    fun recomputeLiveFidelity(
        resamplerActive: Boolean = false,
        channelTransforms: List<TransformationRequirement>? = null,
        dsdDecimated: Boolean? = null,
        dsdIntermediateRateHz: Int? = null,
    ) {
        synchronized(lock) {
            val cached = activeClassificationInput ?: return
            val result = dspChainManager.recomputeLiveFidelity(
                cachedChain = cached.structural.dspChain,
                cachedCrossfeedPreset = cached.structural.crossfeedPreset,
                cachedCrossfeedVoicing = cached.structural.crossfeedVoicing,
                cachedAuditoryCompRefLevel = cached.structural.auditoryCompReferenceLevelDb,
                pipelineDomain = cached.structural.pipelineDomain,
                fidelityPolicy = cached.structural.fidelityPolicy,
                resamplerActive = resamplerActive,
                channelStages = channelTransforms?.let(::channelTransformStages),
                dsdDecimated = dsdDecimated,
            ) ?: return
            val recomputed = if (!result.chainChanged && !result.crossfeedPresetChanged && !result.crossfeedVoicingChanged &&
                !result.auditoryCompRefChanged) cached.structural
                else cached.structural.copy(
                    dspChain = result.newChain,
                    crossfeedPreset = result.newCrossfeedPreset,
                    crossfeedVoicing = result.newCrossfeedVoicing,
                    auditoryCompReferenceLevelDb = result.newAuditoryCompRefLevel,
                )
            val newStructural = recomputed.copy(
                channelTransforms = channelTransforms ?: recomputed.channelTransforms,
                dsdOutputRateHz = when (dsdDecimated) {
                    null -> recomputed.dsdOutputRateHz
                    true -> recomputed.outputSampleRateHz
                    false -> null
                },
                dsdIntermediateRateHz = when (dsdDecimated) {
                    null -> recomputed.dsdIntermediateRateHz
                    true -> dsdIntermediateRateHz?.takeIf { it != recomputed.outputSampleRateHz }
                    false -> null
                },
            )
            val newDynamic = cached.dynamic.copy(
                convolver = result.newConvolverDynamic,
                eq = result.newEqDynamic,
            )
            val newInput = cached.copy(
                structural = newStructural,
                dynamic = newDynamic,
                version = cached.version + 1L,
            )
            if (newInput.copy(version = cached.version) == cached) return
            setActiveClassificationInput(newInput)
            diagnosticsPublisher.updateRenderFidelity(
                RenderFidelityComputer.compute(newInput),
                newInput.dynamic.convolver,
            )
        }
    }

    /** Session-captured DVC state from [activeClassificationInput]. False when no session. */
    val structuralDvcEnabled: Boolean
        get() = activeClassificationInput?.structural?.dvcEnabled ?: false
}
