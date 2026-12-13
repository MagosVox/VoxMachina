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

import android.hardware.usb.UsbDevice
import android.hardware.usb.UsbDeviceConnection
import android.os.PowerManager
import android.util.Log
import com.voxmachinaaudio.player.audio.DescriptorProfile
import com.voxmachinaaudio.player.audio.HeadroomApplier
import com.voxmachinaaudio.player.audio.FrameMath
import com.voxmachinaaudio.player.audio.NativeUsbByteSink
import com.voxmachinaaudio.player.audio.PcmFloatSource
import com.voxmachinaaudio.player.audio.StreamSpec
import com.voxmachinaaudio.player.audio.TransportBudget
import com.voxmachinaaudio.player.audio.TransportConfig
import com.voxmachinaaudio.player.audio.dsd.DsdByteSource
import com.voxmachinaaudio.player.audio.dsd.DsdRate
import com.voxmachinaaudio.player.audio.dsd.DsdStreamInfo
import com.voxmachinaaudio.player.audio.source.PcmByteSource
import com.voxmachinaaudio.player.audio.source.PipelineDomain
import com.voxmachinaaudio.player.audio.toNativeGainDomain
import com.voxmachinaaudio.player.audio.gainShiftBits
import com.voxmachinaaudio.player.audio.UsbIsoMath
import com.voxmachinaaudio.player.audio.device.DsdTransportOverride
import com.voxmachinaaudio.player.audio.diagnostics.ChannelBalanceDynamicState
import com.voxmachinaaudio.player.audio.diagnostics.ClassificationInputSnapshot
import com.voxmachinaaudio.player.audio.diagnostics.ConvolverDynamicState
import com.voxmachinaaudio.player.audio.diagnostics.DspStage
import com.voxmachinaaudio.player.audio.diagnostics.DsdTransportMode
import com.voxmachinaaudio.player.audio.diagnostics.DvcDynamicState
import com.voxmachinaaudio.player.audio.diagnostics.DynamicTruthSnapshot
import com.voxmachinaaudio.player.audio.diagnostics.EqDynamicState
import com.voxmachinaaudio.player.audio.diagnostics.IronFurnaceDynamicState
import com.voxmachinaaudio.player.audio.diagnostics.RenderFidelity
import com.voxmachinaaudio.player.audio.diagnostics.RenderFidelityComputer
import com.voxmachinaaudio.player.audio.diagnostics.RenderTruth
import com.voxmachinaaudio.player.audio.diagnostics.ResamplerConfiguration
import com.voxmachinaaudio.player.audio.diagnostics.StructuralTruth
import com.voxmachinaaudio.player.common.FidelityPolicy
import com.voxmachinaaudio.player.audio.source.SourceFormat
import com.voxmachinaaudio.player.audio.transform.TransformationFactory
import com.voxmachinaaudio.player.audio.device.DeviceQuirkProfile
import com.voxmachinaaudio.player.audio.device.DeviceQuirkRegistry
import com.voxmachinaaudio.player.engine.policy.SourceAdmissionPolicy
import com.voxmachinaaudio.player.engine.policy.SourceAdmissionResult
import com.voxmachinaaudio.player.engine.policy.TransformationRequirement
import com.voxmachinaaudio.player.engine.usb.AcFunnel
import kotlin.math.ceil
import com.voxmachinaaudio.player.common.MODULATED_DSD_DISPLAY_NAME

/**
 * Assembles [StreamingSession] instances so higher layers do not manually
 * wire the session graph.
 *
 * Enforces source admission policy before session construction.
 * Applies supported transformations (e.g. mono→stereo duplication)
 * when the policy requires them. Rejects sources that cannot be
 * made admissible.
 *
 * Builds sessions for all regime-selected payload formats
 * (S24_3LE, S32_LE, S24_IN_32, S24_IN_32_LSB) with optional
 * EQ processing and source transformations.
 */
object SessionFactory {

    private const val TAG = "SessionFactory"

    /**
     * Result of session assembly.
     *
     * Carries the session and all metadata assembled during factory construction.
     * Sub-charter Law SR3: render truth is assembled at pipeline assembly time.
     */
    data class SessionAssemblyResult(
        val session: StreamingSession,
        val renderMetadata: RenderTruth,
        val resamplerConfig: ResamplerConfiguration?,
        /** Static transport configuration — assembled from profile/spec. Law T4. */
        val transportConfig: TransportConfig,
        /** Unified resource budget — one truth for all downstream consumers. */
        val transportBudget: TransportBudget,
        /** Cached snapshot for live fidelity recompute on
         * hot-swap. Null for DSD paths (hardcoded fidelity).
         */
        val classificationInput: ClassificationInputSnapshot? = null,
    )

    /**
     * Assemble a streaming session from settled truth.
     *
     * The session is format-agnostic — it delegates packing to [PcmPacker]
     * via the [StreamSpec.payloadFormat]. Supported formats: S24_3LE, S32_LE,
     * S24_IN_32, S24_IN_32_LSB.
     *
     * All inputs must be already-settled truth. The factory does not
     * scan descriptors, select policy, or reinterpret sample rates.
     *
     * Evaluates source admission policy and applies supported
     * transformations before construction. Throws
     * [IllegalArgumentException] if the source cannot be admitted.
     *
     * Returns [SessionAssemblyResult] containing the session and
     * assembled render metadata. Sub-charter Law SR3, T1.
     *
     * @param device The USB device (needed for interface claiming).
     * @param connection The open USB device connection.
     * @param profile The chosen descriptor profile.
     * @param spec The chosen stream spec.
     * @param source The PCM float source (tone, silence, or decoded audio).
     * @param sourceSampleRateHz Original source sample rate (before any transforms).
     * @param targetFrames Total frames to stream (sampleRateHz × durationSeconds).
     * @param eqProcessor Optional EQ processor. Absent under BIT_PERFECT.
     * @throws IllegalArgumentException if the source fails admission policy
     *   and cannot be transformed into an admissible shape.
     */
    fun createSession(
        device: UsbDevice,
        connection: UsbDeviceConnection,
        profile: DescriptorProfile,
        spec: StreamSpec,
        source: PcmFloatSource,
        sourceSampleRateHz: Int,
        targetFrames: Long,
        wakeLock: PowerManager.WakeLock? = null,
        quirkProfile: DeviceQuirkProfile = DeviceQuirkRegistry.DEFAULT,
        eqProcessor: com.voxmachinaaudio.player.engine.dsp.EqProcessor? = null,
        /** Optional convolver processor. Absent under BIT_PERFECT and when no IR is loaded. */
        convolverProcessor: com.voxmachinaaudio.player.engine.dsp.ConvolverProcessor? = null,
        /** A room that was wanted and whose build failed (null when built, or not wanted): seeds the Convolver row's failure fact. */
        roomBuildFailure: com.voxmachinaaudio.player.audio.diagnostics.RoomBuildFailure? = null,
        /** Optional crossfeed processor. Absent under BIT_PERFECT and when crossfeed disabled. */
        crossfeedProcessor: com.voxmachinaaudio.player.engine.dsp.CrossfeedProcessor? = null,
        /** Optional auditory compensation processor. Absent under BIT_PERFECT and when disabled. */
        auditoryCompProcessor: com.voxmachinaaudio.player.engine.dsp.AuditoryCompProcessor? = null,
        /** The tempered stage. Absent under a policy that refuses the chain. */
        temperedProcessor: com.voxmachinaaudio.player.engine.tempered.TemperedProcessor? = null,
        bitPerfect: Boolean = false,
        clockRangeQuerySucceeded: Boolean = true,
        scanBaselineRateHz: Int = spec.sampleRateHz,
        postSetCurDelayOverrideMs: Long? = null,
        reservoirCapacityOverrideBytes: Int? = null,
        postSetInterfaceDelayOverrideMs: Int? = null,
        setInterfaceRetryCountOverride: Int? = null,
        forceIfaceResetOverride: Boolean? = null,
        digitalVolumeEnabled: Boolean = false,
        digitalVolumeDb: Float = 0f,
        dsdDecimated: Boolean = false,
        /** Real fidelity policy this session was built under;
         * populates StructuralTruth.fidelityPolicy.
         */
        fidelityPolicy: FidelityPolicy = FidelityPolicy.WIDE,
        /** The EFFECTIVE DSD transport override this session was
         * built under (the caller derives it with effectiveDsdTransportOverride); populates
         * StructuralTruth.dsdTransportOverride.
         */
        dsdTransportOverride: DsdTransportOverride = DsdTransportOverride.DEFAULT,
        /** Real Channel Balance left dB for the
         * DynamicTruthSnapshot. Honored by the engine when DVC is engaged.
         */
        channelBalanceLeftDb: Float = 0f,
        /** Real Channel Balance right dB. */
        channelBalanceRightDb: Float = 0f,
        /** Float pipeline ring buffer for buffer EOS clear. Bypasses GainSource cast blind spot. */
        floatPipelineBuffer: com.voxmachinaaudio.player.audio.source.PcmFloatBuffer? = null,
        /** Source is DSD (decimation path).
         * Narrows FLOAT32 sink arming to BP+DSD+DVC only; BP+mono-on-stereo-DAC lands
         * in INTEGER_PASSTHROUGH (not this FLOAT32 arm).
         */
        sourceIsDsd: Boolean = false,
        /** Resampler filter mode (boot value, Law T4; mode may be updated mid-session). */
        filterMode: com.voxmachinaaudio.player.audio.transform.ResamplerFilterMode =
            com.voxmachinaaudio.player.audio.transform.ResamplerFilterMode.MATHEMATICAL,
        /** Whether ReplayGain was enabled at session build.
         * Captured into [StructuralTruth.replayGainEnabled]. Same treatment as [digitalVolumeEnabled].
         */
        replayGainEnabled: Boolean = false,
        /**
         * Dither-disable mode: the Burr.
         *
         * When `true` AND the packer actually dithers (output bit depth < 32 — the only place TPDF is
         * applied; `packS32_LE` never dithers, §PK1), the session is built with `ditherSource = null`
         * (DitherMode.NONE — round without dither, The Burr). This is honoured on EVERY sub-32-bit
         * non-BP session, not only narrowing ones — see [shouldDitherProgramAudio].
         *
         * When `false` (default), the session is built with a fresh
         * [com.voxmachinaaudio.player.audio.dither.RandomDitherSource] per the engine default
         * (Honed / TPDF). At 32-bit output the flag is moot — the packer never dithers regardless.
         *
         * **arch.DSP.5:** a fresh [RandomDitherSource][com.voxmachinaaudio.player.audio.dither.RandomDitherSource]
         * is constructed here at session-build time, NEVER cached in the override store.
         *
         * `bitPerfect = true` sessions always use `ditherSource = null` regardless of this flag
         * (the BP guard takes priority, first statement of [shouldDitherProgramAudio]).
         *
         * @param whetstoneRawTruncation `true` = The Burr; `false` = Honed (TPDF).
         */
        whetstoneRawTruncation: Boolean = false,
        /**
         * True iff the DSD source's declared DSDIFF channel order was WITNESSED (resolved by
         * `DsdiffChannelOrderResolver`), never the count-only `ChannelLayout
         * .inferFromChannelCount` assumption. Populates [RenderTruth.PcmRender
         * .dsdiffChannelOrderWitnessed], which drives the Pipeline Card's "Order" caveat row.
         * Default `false` keeps the count-only channel-order assumption for every non-DSDIFF-witnessed caller.
         */
        dsdiffChannelOrderWitnessed: Boolean = false,
        /** AC-interface claim funnel, threaded to
         * [PacedStreamingSession]. See its KDoc for the full contract.
         */
        runOnAc: AcFunnel = AcFunnel.PASSTHROUGH,
        /** The phase-0 channel stages already applied to [source] BEFORE it reached the
         * session's swappable (the Wide conform to the Wide wire, `TransformationFactory.wideConformStages`). They
         * join the admission's own channel transforms in the render truth and the dspChain; empty otherwise.
         */
        preConformedTransforms: List<TransformationRequirement> = emptyList(),
    ): SessionAssemblyResult {
        val sourceFormat = SourceFormat(
            sampleRateHz = source.sampleRateHz,
            channelCount = source.channelCount,
            sourceBitDepth = source.sourceBitDepth,
            description = "session source",
        )
        val admission = SourceAdmissionPolicy.evaluate(
            sourceFormat = sourceFormat,
            targetSampleRateHz = spec.sampleRateHz,
            targetChannelCount = spec.channelCount,
            filterMode = filterMode,
        )

        // Under WIDE every source is already the Wide wire here (stereo, or mono on a DAC with no stereo alternate):
        // the dispatcher conformed it before the swappable (TransformationFactory.conformSwapSource, with the fixed
        // per-layout NORM gain), so admission sees the source's channel count equal to the spec's and adds no
        // channel stage. No path reaches this build with a channel count other than the wire's under Wide (its only
        // production caller conforms first), which is why admission here needs no fold-to-mono gate.
        val resolvedSource = TransformationFactory.applyIfNeeded(source, admission)

        val channelTransforms: List<TransformationRequirement>
        val resamplePlan = when (admission) {
            is SourceAdmissionResult.RequiresTransformation -> {
                channelTransforms = preConformedTransforms + admission.requirements.filter {
                    it != TransformationRequirement.RESAMPLE
                }
                admission.resamplePlan
            }
            else -> {
                channelTransforms = preConformedTransforms
                null
            }
        }

        if (resolvedSource !== source) {
            val transformedFormat = SourceFormat(
                sampleRateHz = resolvedSource.sampleRateHz,
                channelCount = resolvedSource.channelCount,
                sourceBitDepth = resolvedSource.sourceBitDepth,
                description = "transformed session source",
            )
            val postAdmission = SourceAdmissionPolicy.evaluate(
                sourceFormat = transformedFormat,
                targetSampleRateHz = spec.sampleRateHz,
                targetChannelCount = spec.channelCount,
            )
            when (postAdmission) {
                is SourceAdmissionResult.Admitted -> {
                    Log.i(TAG, "Source admitted after transformation: " +
                        "${source.channelCount}ch/${source.sampleRateHz}Hz → " +
                        "${resolvedSource.channelCount}ch/${resolvedSource.sampleRateHz}Hz")
                }
                else -> {
                    val detail = when (postAdmission) {
                        is SourceAdmissionResult.Rejected ->
                            postAdmission.reasons.joinToString { it.message }
                        is SourceAdmissionResult.RequiresTransformation ->
                            postAdmission.requirements.joinToString { it.label }
                        else -> "unknown"
                    }
                    throw IllegalArgumentException(
                        "Source still not admissible after transformation: [$detail]"
                    )
                }
            }
        }

        // --- Assemble render truth (Law SR3, T1) ---
        // BIT_PERFECT: no headroom, no attenuation — signal passes unmodified.
        // When EqProcessor is active, it owns all pre-EQ gain
        // (preamp + userHeadroom + autoAttenuation). HeadroomApplier applies the
        // doctrinal safety-net for non-EQ float sessions (defines LOSSLESS_PROCESSING tier).
        // Scoped exception: the tempered stage's per-track `H_t` (its own lift's room, never above the file's own peak) is not pre-EQ gain in this sense and is not counted (architecture.md arch.DSP.1(d)).
        val eqOwnsGain = eqProcessor != null
        val headroomDb: Float? = when {
            bitPerfect -> null
            eqOwnsGain -> null
            else -> HeadroomApplier.STABLE_HEADROOM_DB  // Doctrinal constant — defines LOSSLESS_PROCESSING
        }
        val resampled = sourceSampleRateHz != spec.sampleRateHz
        val resamplerMode = resamplePlan?.mode
        val resampleRatio = if (resampled) {
            spec.sampleRateHz.toDouble() / sourceSampleRateHz.toDouble()
        } else null

        // The native post-reservoir ApplyGain stage
        // dithers its multiply-truncate quantization step when DVC is engaged
        // and bit depth < 32. On float pipeline sessions this is additive to
        // the PcmPacker dither — both fire independently, honestly double-
        // dithering the path (each decorrelates a different independent
        // quantization event; total noise floor rises ~1.5 dB but stays far
        // below audibility). See Codex "On Double Dithering".
        // Display-only flag — the fidelity computer reads dither
        // stage presence from `dspChain`, not this boolean.
        val sessionGainDitherActive = digitalVolumeEnabled && spec.bitResolution < 32

        // Build the ordered list of DspStage values actually wired into THIS
        // session's signal path. The fidelity computer iterates this
        // list and applies the canonical StageClassification table per
        // diag.F2 and diag.F4 (Stage Applicability).
        val dspChain = buildList {
            // 1. Source decode (always first)
            add(DspStage.SOURCE_DECODE)

            // 2. DSD-to-PCM decimation (DSD source forced to PCM fallback)
            if (dsdDecimated) {
                add(DspStage.DSD_TO_PCM_DECIMATION)
            }

            // 3. Channel transforms (phase 0), built by channelTransformStages() so the composition is
            // unit-testable directly (see WitnessedDownmixG1Test).
            addAll(channelTransformStages(channelTransforms))

            // 4. Float-domain DSP stages (Tempered, EQ, Crossfeed, Auditory Comp, Convolver). The tempered stage is
            //    shown while it runs (a non-identity resolution); the live recompute follows it after.
            if (temperedProcessor?.isActive == true) {
                add(DspStage.TEMPERED)
            }
            if (eqProcessor != null) {
                add(DspStage.EQUALIZER)
            }
            if (crossfeedProcessor != null) {
                add(DspStage.CROSSFEED)
            }
            if (auditoryCompProcessor != null) {
                add(DspStage.AUDITORY_COMPENSATION)
            }
            if (convolverProcessor != null) {
                add(DspStage.CONVOLVER)
            }

            // 5. Resampler
            if (resampled) {
                add(DspStage.RESAMPLER_IRON_FURNACE)
            }

            // 6. HeadroomApplier — defines LOSSLESS_PROCESSING tier per Codex
            //    Entry XXI when no DSP_ACTIVE stage dominates.
            if (headroomDb != null) {
                add(DspStage.HEADROOM_APPLIER)
            }

            // 7. Float-to-int packing
            if (spec.bitResolution == 32) {
                add(DspStage.PCM_PACKER_S32_LE)
            } else {
                add(DspStage.PCM_PACKER_DITHERED)
            }

            // 8. Post-reservoir gain stages — only present when DVC is engaged
            if (digitalVolumeEnabled) {
                if (spec.bitResolution == 32) {
                    add(DspStage.APPLY_GAIN_S32)
                } else {
                    add(DspStage.APPLY_GAIN_DITHERED)
                }
                add(DspStage.DVC_GAIN)
            }
        }

        // Build ClassificationInputSnapshot.
        //
        // The new fidelity computer reads from this snapshot exclusively.
        // The dynamic side carries display state for downstream consumers;
        // the classifier reads only structural.dspChain + structural.dvcEnabled.
        // The committed IR's facts, read ONCE as one snapshot: name, taps, partitions and peak gain come from the same kernel.
        val irFacts = convolverProcessor?.committedIrFacts
        val structural = StructuralTruth(
            outputSampleRateHz = spec.sampleRateHz,
            outputBitDepth = spec.bitResolution,
            outputChannelCount = spec.channelCount,
            payloadFormat = spec.payloadFormat,
            pipelineDomain = PipelineDomain.FLOAT32,
            sourceSampleRateHz = sourceSampleRateHz,
            channelTransforms = channelTransforms,
            resamplerMode = resamplerMode,
            resampleRatio = resampleRatio,
            fidelityPolicy = fidelityPolicy,
            dsdTransportOverride = dsdTransportOverride,
            dvcEnabled = digitalVolumeEnabled,
            dspChain = dspChain,
            dsdOutputRateHz = if (dsdDecimated) spec.sampleRateHz else null,
            dsdIntermediateRateHz = if (dsdDecimated && resampled) sourceSampleRateHz else null,
            crossfeedPreset = crossfeedProcessor?.preset,
            crossfeedVoicing = crossfeedProcessor?.voicing,
            auditoryCompReferenceLevelDb = auditoryCompProcessor?.referenceLevelDb,
            convolverIrName = irFacts?.displayName,
            convolverIrTaps = irFacts?.taps,
            convolverIrPartitions = irFacts?.partitions,
            convolverIrPeakGainDb = irFacts?.peakGain?.db,
            convolverIrPeakGainHz = irFacts?.peakGain?.hz,
            convolverIrFileFrames = irFacts?.fileFrames,
            replayGainEnabled = replayGainEnabled,
        )
        // Seed EQ dynamic state completely at assembly time so
        // consumers reading DynamicTruthSnapshot.eq.preampDb / userHeadroomDb
        // before the first recomputeLiveFidelity see correct values, not 0f defaults.
        // The same rtPreampDb / rtUserHeadroomDb expressions are computed again
        // 25 lines below for RenderTruth; keep them in sync if either changes.
        val assemblyPreampDb = eqProcessor?.preampDb() ?: 0f
        val assemblyUserHeadroomDb = eqProcessor?.userHeadroomDb()
            ?: if (headroomDb != null) headroomDb else 0f
        val dynamic = DynamicTruthSnapshot(
            eq = EqDynamicState(
                masterEnabled = eqProcessor != null,
                preampDb = assemblyPreampDb,
                userHeadroomDb = assemblyUserHeadroomDb,
            ),
            convolver = ConvolverDynamicState(
                masterEnabled = convolverProcessor != null,
                loadedIrName = irFacts?.displayName,
                loadedIrSourceSampleRateHz = irFacts?.sourceRateHz,
                activeIrSampleRateHz = if (convolverProcessor != null) spec.sampleRateHz else null,
                activeIrTaps = irFacts?.taps,
                activeIrPartitions = irFacts?.partitions,
                activeIrPeakGainDb = irFacts?.peakGain?.db,
                activeIrPeakGainHz = irFacts?.peakGain?.hz,
                activeIrFileFrames = irFacts?.fileFrames,
                roomBuildFailure = if (convolverProcessor == null) roomBuildFailure else null,
            ),
            dvc = DvcDynamicState(gainDb = digitalVolumeDb),
            channelBalance = ChannelBalanceDynamicState(
                leftDb = channelBalanceLeftDb,
                rightDb = channelBalanceRightDb,
            ),
            ironFurnace = IronFurnaceDynamicState(filterMode = filterMode),
        )
        val classificationInput = ClassificationInputSnapshot(
            structural = structural,
            dynamic = dynamic,
            version = 0L, // Monotonic versioning lands when DiagnosticSurface arrives
        )
        val fidelity = RenderFidelityComputer.compute(classificationInput)

        // Gain staging truth for RenderTruth
        val rtPreampDb = eqProcessor?.preampDb() ?: 0f
        val rtUserHeadroomDb = eqProcessor?.userHeadroomDb()
            ?: if (headroomDb != null) headroomDb else 0f
        val rtAutoAttenuationDb = eqProcessor?.autoAttenuationDb() ?: 0f
        val rtEffectivePreGainDb = if (eqOwnsGain) {
            eqProcessor!!.effectivePreGainDb()
        } else {
            headroomDb ?: 0f  // Safety-net or 0 for bit-perfect
        }

        // Capture the REAL dither decision here so RenderTruth carries the truth, not the proxy.
        // Uses the same arguments as the ditherSource assignment below.
        // This is a pure predicate call — no side effects, no source construction.
        val programDitherApplied = shouldDitherProgramAudio(
            bitPerfect = bitPerfect,
            whetstoneRawTruncation = whetstoneRawTruncation,
            outputBitDepthBits = spec.bitResolution,
        )

        val renderMetadata = RenderTruth.PcmRender(
            outputSampleRateHz = spec.sampleRateHz,
            outputBitDepth = spec.bitResolution,
            outputChannelCount = spec.channelCount,
            payloadFormat = spec.payloadFormat,
            resamplerMode = resamplerMode,
            resampleRatio = resampleRatio,
            channelTransforms = channelTransforms,
            // Only the Wide conform produces preConformedTransforms (the dispatcher's wideConformStages); admission adds none under Wide.
            channelConformFixedGain = preConformedTransforms.isNotEmpty(),
            headroomDb = headroomDb,
            fidelity = fidelity,
            digitalVolumeEnabled = digitalVolumeEnabled,
            digitalVolumeDb = digitalVolumeDb,
            // Channel Balance is gated on DVC inside the engine,
            // so the float pipeline doesn't need its own balance fields — they
            // default to 0f. The pipeline card's BALANCE row reads live engine
            // state, not session-captured values.
            effectivePreGainDb = rtEffectivePreGainDb,
            preampDb = rtPreampDb,
            userHeadroomDb = rtUserHeadroomDb,
            autoAttenuationDb = rtAutoAttenuationDb,
            // §PK1: TPDF active for non-bit-perfect float sessions, except S32_LE (lossless, packer ignores dither).
            // Display-only flag. This is a proxy — see programDitherApplied for the truth. The Whetstone offer
            // READS it as the Engine's fact (`annexActive`); it is Burr-independent.
            packerDitherActive = !bitPerfect && spec.bitResolution < 32,
            // The REAL shouldDitherProgramAudio() result.
            // False under The Burr (no dither), true under Honed (TPDF) — per the same decision
            // that drives ditherSource below. Computed once above; avoids duplicating the call.
            programDitherApplied = programDitherApplied,
            // Native ApplyGain dithers when DVC engaged, same S32 exemption.
            // Channel Balance is gated on DVC, so DVC's flag covers it. Display-only flag.
            gainDitherActive = sessionGainDitherActive,
            // DSD→PCM fallback output rate (always the DAC rate)
            // and intermediate rate (only non-null when IF bridged the gap).
            dsdOutputRateHz = if (dsdDecimated) spec.sampleRateHz else null,
            dsdIntermediateRateHz = if (dsdDecimated && resampled) sourceSampleRateHz else null,
            // Crossfeed presence baked at session build.
            crossfeedActive = crossfeedProcessor != null,
            // Auditory compensation presence baked at session build.
            auditoryCompActive = auditoryCompProcessor != null,
            // Convolver presence in the chain.
            // The pipeline card uses these fields to render the CONVOLUTION
            // row. The fidelity classifier reads CONVOLVER stage presence
            // from dspChain, not this display flag.
            convolverActive = convolverProcessor != null,
            convolverIrName = irFacts?.displayName,
            convolverIrTaps = irFacts?.taps,
            convolverPartitions = irFacts?.partitions,
            convolverPeakGainDb = irFacts?.peakGain?.db,
            convolverPeakGainHz = irFacts?.peakGain?.hz,
            convolverIrFileFrames = irFacts?.fileFrames,
            convolverIrSourceRateHz = irFacts?.sourceRateHz,
            dsdiffChannelOrderWitnessed = dsdiffChannelOrderWitnessed,
        )

        // Derived from the built resampler's description (ResamplerConfiguration.of: the one builder); no literal of
        // the retired kernel remains.
        val resamplerConfig = if (resamplePlan != null) {
            ResamplerConfiguration.of(resamplePlan, spec.channelCount)
        } else null

        // --- Assemble TransportConfig (Law T4 — static, settled here) ---
        val bytesPerFrame = FrameMath.bytesPerFrame(spec.channelCount, spec.subslotSize)
        val packetRate = UsbIsoMath.packetRateHz(profile.endpointInterval, profile.usbSpeedClass)
        val nominalPacketLength = UsbIsoMath.nominalPacketLengthBytes(
            sampleRateHz = spec.sampleRateHz,
            packetRateHz = packetRate,
            bytesPerFrame = bytesPerFrame,
        )
        // Static requested feedback width.
        val feedbackWidthRequested = UsbIsoMath.feedbackWidthRequested(
            descriptorMaxPacketSize = spec.feedbackMaxPacketSize,
            // profile.usbSpeedClass, NOT spec.usbSpeedClass — the
            // same source NativeUsbByteSink :198 reads for its own
            // feedbackPacketSize fallback (the rule this replicates).
            speedClass = profile.usbSpeedClass,
            feedbackEndpointAddress = spec.feedbackEndpointAddress,
            // spec.syncType direct — feedbackWidthRequested takes
            // the typed SyncType enum, not native's raw ABI int;
            // the same field NativeUsbByteSink.open forwards to
            // native via toNativeSyncType().
            syncType = spec.syncType,
        )
        val transportConfig = TransportConfig(
            alternateSetting = profile.alternateSetting,
            endpointAddress = spec.endpointAddress,
            feedbackEndpointAddress = spec.feedbackEndpointAddress,
            feedbackMaxPacketSize = spec.feedbackMaxPacketSize,
            feedbackEndpointInterval = spec.feedbackEndpointInterval,
            usbSpeedClass = spec.usbSpeedClass,
            syncType = spec.syncType,
            maxPacketSize = spec.maxPacketSize,
            bytesPerFrame = bytesPerFrame,
            endpointInterval = profile.endpointInterval,
            packetRateHz = packetRate,
            nominalPacketLengthBytes = nominalPacketLength,
            feedbackWidthRequested = feedbackWidthRequested,
            // The dwell the session hands the native open, resolved by the session's own function.
            postSetInterfaceDelayMs = PacedStreamingSession.resolvePostSetInterfaceDelayMs(postSetInterfaceDelayOverrideMs),
        )

        val budget = TransportBudget.assemble(
            sampleRateHz = spec.sampleRateHz,
            channelCount = spec.channelCount,
            subslotSize = spec.subslotSize,
            packetRateHz = packetRate,
            pipelineDomain = PipelineDomain.FLOAT32,
        )
        // The readout names the ring native will hold, by native's own sizing function.
        val heldReservoirBytes = NativeUsbByteSink.reservoirCapacityFor(
            budget.sampleRateHz, budget.bytesPerFrame, reservoirCapacityOverrideBytes ?: 0,
        )
        val configWithBudget = transportConfig.copy(budgetSummary = budget.diagnosticSummary(heldReservoirBytes))
        Log.i(TAG, "Budget: ${budget.diagnosticSummary(heldReservoirBytes)}")

        val sink = NativeUsbByteSink().apply {
            maxInflightMs = budget.maxInflightMs
            this.reservoirCapacityOverrideBytes = reservoirCapacityOverrideBytes ?: 0
            pipelineDomain = PipelineDomain.FLOAT32.toNativeGainDomain()
            gainShiftBits = spec.payloadFormat.gainShiftBits()
            // Arm integrity checkpoint for FLOAT32-under-BP
            // sessions (BP+DSD+DVC decimation path only).
            // BP+mono-on-stereo-DAC is excluded — that path lands in INTEGER_PASSTHROUGH
            // and is witnessed there.
            // Mirrors INTEGER_PASSTHROUGH pattern (SF:770-771) and DSD_NATIVE (SF:995-996).
            if (bitPerfect && sourceIsDsd) {
                integrityEligible = true
                integrityCheckpointInterval = budget.framesPerChunk * bytesPerFrame
            }
        }
        val session = PacedStreamingSession(
            device = device,
            connection = connection,
            profile = profile,
            spec = spec,
            source = resolvedSource,
            sink = sink,
            targetFrames = targetFrames,
            wakeLock = wakeLock,
            quirkProfile = quirkProfile,
            eqProcessor = eqProcessor,
            convolverProcessor = convolverProcessor,
            crossfeedProcessor = crossfeedProcessor,
            auditoryCompProcessor = auditoryCompProcessor,
            temperedProcessor = temperedProcessor,
            bitPerfect = bitPerfect,
            pipelineDomain = PipelineDomain.FLOAT32,
            dvcEnabled = digitalVolumeEnabled,
            sourceIsDsd = sourceIsDsd,
            clockRangeQuerySucceeded = clockRangeQuerySucceeded,
            scanBaselineRateHz = scanBaselineRateHz,
            postSetCurDelayOverrideMs = postSetCurDelayOverrideMs,
            postSetInterfaceDelayOverrideMs = postSetInterfaceDelayOverrideMs,
            setInterfaceRetryCountOverride = setInterfaceRetryCountOverride,
            forceIfaceResetOverride = forceIfaceResetOverride,
            budget = budget,
            // §PK1: TPDF dither for all non-bit-perfect float sessions
            // whose output is sub-32-bit. S32_LE ignores dither internally (lossless — packS32_LE
            // never dithers). Silence path uses NONE.
            //
            // Decision delegated to shouldDitherProgramAudio()
            // (WhetstoneDitherDecision.kt), a pure predicate.
            // The Burr is honoured wherever the packer dithers (output < 32), not only narrowing.
            // arch.DSP.5: fresh RandomDitherSource per session, NEVER cached in the override store.
            ditherSource = if (shouldDitherProgramAudio(
                    bitPerfect = bitPerfect,
                    whetstoneRawTruncation = whetstoneRawTruncation,
                    outputBitDepthBits = spec.bitResolution,
                )
            ) {
                com.voxmachinaaudio.player.audio.dither.RandomDitherSource()
            } else {
                null
            },
            floatPipelineBuffer = floatPipelineBuffer,
            runOnAc = runOnAc,
        )

        Log.i(TAG, "Session assembled: fidelity=$fidelity, resampled=$resampled, " +
            "channelTransforms=${channelTransforms.map { it.name }}, " +
            "headroom=${headroomDb}dB")

        return SessionAssemblyResult(
            session = session,
            renderMetadata = renderMetadata,
            resamplerConfig = resamplerConfig,
            transportConfig = configWithBudget,
            transportBudget = budget,
            classificationInput = classificationInput,
        )
    }

    /**
     * Assemble an integer bypass session from settled truth.
     *
     * The integer bypass pipeline delivers raw PCM bytes from decoder to DAC
     * with zero float32 conversion. No headroom, no EQ, no quantization.
     * [BytePassthroughFormatter][com.voxmachinaaudio.player.audio.BytePassthroughFormatter]
     * handles structural formatting only (containerization, zero-padding).
     *
     * **Activation criteria** (all must hold):
     * 1. `fidelityPolicy == BIT_PERFECT`
     * 2. Source encoding is integer PCM (not float32, not DSD)
     * 3. Source bit depth matches transport bit depth
     * 4. Source sample rate matches transport sample rate
     * 5. Source channel count matches transport channel count
     * 6. No transforms required (no resampling, no channel reshape)
     *
     * The caller (orchestrator/engine) is responsible for verifying these
     * conditions before calling this method. This method does not re-evaluate
     * admission policy — the decision is already made.
     *
     * @param device The USB device (needed for interface claiming).
     * @param connection The open USB device connection.
     * @param profile The chosen descriptor profile.
     * @param spec The chosen stream spec.
     * @param byteSource The PCM byte source (integer bypass pipeline).
     * @param sourceBytesPerSample Bytes per sample in the source (2, 3, or 4).
     * @param sourceSampleRateHz Source sample rate (must match spec).
     * @param targetFrames Total frames to stream.
     */
    fun createIntegerSession(
        device: UsbDevice,
        connection: UsbDeviceConnection,
        profile: DescriptorProfile,
        spec: StreamSpec,
        byteSource: PcmByteSource,
        sourceBytesPerSample: Int,
        sourceSampleRateHz: Int,
        targetFrames: Long,
        wakeLock: PowerManager.WakeLock? = null,
        quirkProfile: DeviceQuirkProfile = DeviceQuirkRegistry.DEFAULT,
        clockRangeQuerySucceeded: Boolean = true,
        scanBaselineRateHz: Int = spec.sampleRateHz,
        postSetCurDelayOverrideMs: Long? = null,
        reservoirCapacityOverrideBytes: Int? = null,
        postSetInterfaceDelayOverrideMs: Int? = null,
        setInterfaceRetryCountOverride: Int? = null,
        forceIfaceResetOverride: Boolean? = null,
        digitalVolumeEnabled: Boolean = false,  // Integer bypass honors live DV state
        digitalVolumeDb: Float = 0f,            // Real DVC dB for DynamicTruthSnapshot
        channelBalanceLeftDb: Float = 0f,       // Per-channel attenuation
        channelBalanceRightDb: Float = 0f,      // Per-channel attenuation
        // Real fidelity policy + DSD override for StructuralTruth.
        // Integer bypass is structurally only reachable under BIT_PERFECT, but the value is still
        // plumbed (no placeholder) per the StructuralTruth contract.
        fidelityPolicy: FidelityPolicy = FidelityPolicy.BIT_PERFECT,
        dsdTransportOverride: DsdTransportOverride = DsdTransportOverride.DEFAULT,
        /** Whether ReplayGain was enabled at session build.
         * Captured into [StructuralTruth.replayGainEnabled]. Same treatment as [digitalVolumeEnabled].
         */
        replayGainEnabled: Boolean = false,
        /** Channel transforms applied upstream (e.g. DUPLICATE_MONO_TO_STEREO).
         * Default [emptyList] for all non-mono-dupe callers.
         */
        channelTransforms: List<TransformationRequirement> = emptyList(),
        /** AC-interface claim funnel, threaded to
         * [PacedStreamingSession]. See its KDoc for the full contract.
         */
        runOnAc: AcFunnel = AcFunnel.PASSTHROUGH,
    ): SessionAssemblyResult {
        // No admission policy evaluation — integer bypass activates when the EFFECTIVE source
        // format (post-wrap, if any) matches the transport format. For mono-dupe sessions,
        // MonoToStereoByteSource provides the channel-count match upstream of this require;
        // byteSource.channelCount therefore equals spec.channelCount (both == 2) even though
        // the raw source is mono. The caller has already verified all match conditions.

        // Defensive: validate the most critical match condition.
        require(byteSource.sampleRateHz == spec.sampleRateHz) {
            "Integer bypass requires source rate (${byteSource.sampleRateHz}) " +
                "== transport rate (${spec.sampleRateHz})"
        }
        require(byteSource.channelCount == spec.channelCount) {
            "Integer bypass requires post-wrap channels (${byteSource.channelCount}) " +
                "== transport channels (${spec.channelCount})"
        }

        // channelTransforms parameter carries upstream transforms (e.g. DUPLICATE_MONO_TO_STEREO
        // from MonoToStereoByteSource wrap). Callers without an upstream wrap pass emptyList() by default.

        // When DVC is engaged on integer bypass,
        // ApplyGain dithers the S16/S24_3LE/S24_IN_32 quantization step with
        // TPDF. S32_LE is exempt (full int32 range has precision headroom —
        // same rule as PcmPacker's `!bitPerfect && bitResolution < 32` gate).
        // Integer bypass NEVER uses PcmPacker (no float pipeline), so
        // packerDitherActive stays false. Only gainDitherActive tracks this
        // session's single dither site.
        val sessionGainDitherActive = digitalVolumeEnabled && spec.bitResolution < 32

        // Integer bypass dspChain is minimal: SOURCE_DECODE → INTEGER_BYPASS,
        // plus the post-reservoir gain stages when DVC is engaged. There is
        // never any DSP, headroom, or resampling on this path.
        val dspChain = buildList {
            add(DspStage.SOURCE_DECODE)
            add(DspStage.INTEGER_BYPASS)

            // Emit MONO_TO_STEREO when byte-domain duplication is active.
            // Preserves diag.F4 Stage Applicability — stage is present iff transform is wired.
            if (channelTransforms.contains(TransformationRequirement.DUPLICATE_MONO_TO_STEREO)) {
                add(DspStage.MONO_TO_STEREO)
            }

            if (digitalVolumeEnabled) {
                if (spec.bitResolution == 32) {
                    add(DspStage.APPLY_GAIN_S32)
                } else {
                    add(DspStage.APPLY_GAIN_DITHERED)
                }
                add(DspStage.DVC_GAIN)

                // Channel Balance is sub-feature inside the DVC contained
                // heresy. When DVC is engaged AND the user
                // has set non-zero balance, CHANNEL_BALANCE joins the chain.
                if (channelBalanceLeftDb != 0f || channelBalanceRightDb != 0f) {
                    add(DspStage.CHANNEL_BALANCE)
                }
            }
        }

        // Assemble render truth (Law SR3, T1)
        // BIT_PERFECT + integer bypass: no headroom, no DSP, no resampling.
        // Integer bypass + DVC: LOSSLESS_PROCESSING_ATT via the chain's
        // APPLY_GAIN stage + the dvcEnabled flag.
        val structural = StructuralTruth(
            outputSampleRateHz = spec.sampleRateHz,
            outputBitDepth = spec.bitResolution,
            outputChannelCount = spec.channelCount,
            payloadFormat = spec.payloadFormat,
            pipelineDomain = PipelineDomain.INTEGER_PASSTHROUGH,
            sourceSampleRateHz = sourceSampleRateHz,
            channelTransforms = channelTransforms,
            resamplerMode = null,
            resampleRatio = null,
            fidelityPolicy = fidelityPolicy,
            dsdTransportOverride = dsdTransportOverride,
            dvcEnabled = digitalVolumeEnabled,
            dspChain = dspChain,
            replayGainEnabled = replayGainEnabled,
        )
        val dynamic = DynamicTruthSnapshot(
            eq = EqDynamicState(masterEnabled = false),
            convolver = ConvolverDynamicState(masterEnabled = false),
            dvc = DvcDynamicState(gainDb = digitalVolumeDb),
            channelBalance = ChannelBalanceDynamicState(
                leftDb = channelBalanceLeftDb,
                rightDb = channelBalanceRightDb,
            ),
            ironFurnace = IronFurnaceDynamicState(
                filterMode = com.voxmachinaaudio.player.audio.transform.ResamplerFilterMode.MATHEMATICAL,
            ),
        )
        val classificationInput = ClassificationInputSnapshot(
            structural = structural,
            dynamic = dynamic,
            version = 0L,
        )
        val fidelity = RenderFidelityComputer.compute(classificationInput)

        val renderMetadata = RenderTruth.PcmRender(
            outputSampleRateHz = spec.sampleRateHz,
            outputBitDepth = spec.bitResolution,
            outputChannelCount = spec.channelCount,
            payloadFormat = spec.payloadFormat,
            resamplerMode = null,
            resampleRatio = null,
            channelTransforms = channelTransforms,
            headroomDb = null,
            fidelity = fidelity,
            digitalVolumeEnabled = digitalVolumeEnabled,  // Honor caller's intent (Living Gain ApplyGain handles attenuation)
            pipelineDomain = PipelineDomain.INTEGER_PASSTHROUGH,
            // Integer bypass: no gain staging. Explicit zeros per Law P4 (no fabrication).
            effectivePreGainDb = 0f,
            preampDb = 0f,
            userHeadroomDb = 0f,
            autoAttenuationDb = 0f,
            // Integer bypass never goes through PcmPacker, so packer dither is
            // always false on this path. Native
            // ApplyGain dithers the integer-domain multiply-truncate when
            // DVC is engaged or Channel Balance is engaged (and bit depth < 32).
            // Display-only flags.
            packerDitherActive = false,
            // Integer bypass never
            // invokes shouldDitherProgramAudio() — no PcmPacker in this path.
            // Program dither does not apply.
            programDitherApplied = false,
            gainDitherActive = sessionGainDitherActive,
            channelBalanceLeftDb = channelBalanceLeftDb,
            channelBalanceRightDb = channelBalanceRightDb,
        )

        // Assemble TransportConfig (Law T4 — static, settled here)
        val bytesPerFrame = FrameMath.bytesPerFrame(spec.channelCount, spec.subslotSize)
        val packetRate = UsbIsoMath.packetRateHz(profile.endpointInterval, profile.usbSpeedClass)
        val nominalPacketLength = UsbIsoMath.nominalPacketLengthBytes(
            sampleRateHz = spec.sampleRateHz,
            packetRateHz = packetRate,
            bytesPerFrame = bytesPerFrame,
        )
        // Static requested feedback width.
        val feedbackWidthRequested = UsbIsoMath.feedbackWidthRequested(
            descriptorMaxPacketSize = spec.feedbackMaxPacketSize,
            // profile.usbSpeedClass, NOT spec.usbSpeedClass — the
            // same source NativeUsbByteSink :198 reads for its own
            // feedbackPacketSize fallback (the rule this replicates).
            speedClass = profile.usbSpeedClass,
            feedbackEndpointAddress = spec.feedbackEndpointAddress,
            // spec.syncType direct — feedbackWidthRequested takes
            // the typed SyncType enum, not native's raw ABI int;
            // the same field NativeUsbByteSink.open forwards to
            // native via toNativeSyncType().
            syncType = spec.syncType,
        )
        val transportConfig = TransportConfig(
            alternateSetting = profile.alternateSetting,
            endpointAddress = spec.endpointAddress,
            feedbackEndpointAddress = spec.feedbackEndpointAddress,
            feedbackMaxPacketSize = spec.feedbackMaxPacketSize,
            feedbackEndpointInterval = spec.feedbackEndpointInterval,
            usbSpeedClass = spec.usbSpeedClass,
            syncType = spec.syncType,
            maxPacketSize = spec.maxPacketSize,
            bytesPerFrame = bytesPerFrame,
            endpointInterval = profile.endpointInterval,
            packetRateHz = packetRate,
            nominalPacketLengthBytes = nominalPacketLength,
            feedbackWidthRequested = feedbackWidthRequested,
            // The dwell the session hands the native open, resolved by the session's own function.
            postSetInterfaceDelayMs = PacedStreamingSession.resolvePostSetInterfaceDelayMs(postSetInterfaceDelayOverrideMs),
        )

        val budget = TransportBudget.assemble(
            sampleRateHz = spec.sampleRateHz,
            channelCount = spec.channelCount,
            subslotSize = spec.subslotSize,
            packetRateHz = packetRate,
            pipelineDomain = PipelineDomain.INTEGER_PASSTHROUGH,
        )
        // The readout names the ring native will hold, by native's own sizing function.
        val heldReservoirBytes = NativeUsbByteSink.reservoirCapacityFor(
            budget.sampleRateHz, budget.bytesPerFrame, reservoirCapacityOverrideBytes ?: 0,
        )
        val configWithBudget = transportConfig.copy(budgetSummary = budget.diagnosticSummary(heldReservoirBytes))
        Log.i(TAG, "Budget (integer): ${budget.diagnosticSummary(heldReservoirBytes)}")

        val sink = NativeUsbByteSink().apply {
            maxInflightMs = budget.maxInflightMs
            this.reservoirCapacityOverrideBytes = reservoirCapacityOverrideBytes ?: 0
            pipelineDomain = PipelineDomain.INTEGER_PASSTHROUGH.toNativeGainDomain()
            gainShiftBits = spec.payloadFormat.gainShiftBits()
            integrityEligible = true
            integrityCheckpointInterval = budget.framesPerChunk * bytesPerFrame
        }
        val session = PacedStreamingSession(
            device = device,
            connection = connection,
            profile = profile,
            spec = spec,
            sink = sink,
            targetFrames = targetFrames,
            wakeLock = wakeLock,
            quirkProfile = quirkProfile,
            bitPerfect = true,
            pipelineDomain = PipelineDomain.INTEGER_PASSTHROUGH,
            dvcEnabled = digitalVolumeEnabled,
            byteSource = byteSource,
            sourceBytesPerSample = sourceBytesPerSample,
            clockRangeQuerySucceeded = clockRangeQuerySucceeded,
            scanBaselineRateHz = scanBaselineRateHz,
            postSetCurDelayOverrideMs = postSetCurDelayOverrideMs,
            postSetInterfaceDelayOverrideMs = postSetInterfaceDelayOverrideMs,
            setInterfaceRetryCountOverride = setInterfaceRetryCountOverride,
            forceIfaceResetOverride = forceIfaceResetOverride,
            budget = budget,
            runOnAc = runOnAc,
        )

        Log.i(TAG, "Integer session assembled: fidelity=$fidelity, " +
            "sourceBps=$sourceBytesPerSample, pipelineDomain=INTEGER_PASSTHROUGH")

        return SessionAssemblyResult(
            session = session,
            renderMetadata = renderMetadata,
            resamplerConfig = null,
            transportConfig = configWithBudget,
            transportBudget = budget,
            classificationInput = classificationInput,
        )
    }

    /**
     * Assemble a DoP (DSD over PCM) session from settled truth.
     *
     * DoP packs DSD bits into 24-bit PCM frames with marker bytes.
     * The DAC detects the markers and extracts the DSD bitstream.
     * No float conversion, no DSP, no headroom — markers are sacred.
     *
     * The [spec] must carry the DoP carrier rate (176.4kHz for DSD64)
     * and [PayloadFormat.DOP_24]. The caller (PlaybackEngine) has already
     * routed through [DsdRegimeRouter][com.voxmachinaaudio.player.engine.regime.DsdRegimeRouter].
     *
     * Fidelity: [RenderFidelity.LOSSLESS_PROCESSING] — DoP is a lossless
     * transport encoding (DSD bits are preserved bijectively), but the
     * Engine inserts marker bytes (0x05 or 0xFA, alternating) into the
     * upper eight bits of each 24-bit PCM word to signal DSD decode mode
     * to the DAC. These marker bytes are host-invented content the source
     * did not contain, and they fail Codex Entry XXI's Sourced-Byte
     * criterion (WL-SB1). BIT_PERFECT is reserved for native DSD delivery,
     * where every wire byte is sourced
     * from the source audio (modulo lawful bit reversal and channel
     * transpose) or deterministic transport framing.
     */
    fun createDopSession(
        device: UsbDevice,
        connection: UsbDeviceConnection,
        profile: DescriptorProfile,
        spec: StreamSpec,
        dsdByteSource: com.voxmachinaaudio.player.audio.dsd.DsdByteReader,
        dsdStreamInfo: DsdStreamInfo,
        dsdRate: DsdRate,
        targetFrames: Long,
        wakeLock: PowerManager.WakeLock? = null,
        quirkProfile: DeviceQuirkProfile = DeviceQuirkRegistry.DEFAULT,
        clockRangeQuerySucceeded: Boolean = true,
        scanBaselineRateHz: Int = spec.sampleRateHz,
        postSetCurDelayOverrideMs: Long? = null,
        reservoirCapacityOverrideBytes: Int? = null,
        postSetInterfaceDelayOverrideMs: Int? = null,
        setInterfaceRetryCountOverride: Int? = null,
        forceIfaceResetOverride: Boolean? = null,
        /** AC-interface claim funnel, threaded to
         * [PacedStreamingSession]. See its KDoc for the full contract.
         */
        runOnAc: AcFunnel = AcFunnel.PASSTHROUGH,
    ): SessionAssemblyResult {
        val renderMetadata = RenderTruth.DsdRender(
            dsdRateHz = dsdRate.bitRateHz,
            transportMode = DsdTransportMode.DOP,
            channelCount = spec.channelCount,
            outputSampleRateHz = spec.sampleRateHz,
            fidelity = RenderFidelity.LOSSLESS_PROCESSING,
            pipelineDomain = PipelineDomain.DOP,
        )

        val bytesPerFrame = FrameMath.bytesPerFrame(spec.channelCount, spec.subslotSize)
        val packetRate = UsbIsoMath.packetRateHz(profile.endpointInterval, profile.usbSpeedClass)
        val nominalPacketLength = UsbIsoMath.nominalPacketLengthBytes(
            sampleRateHz = spec.sampleRateHz,
            packetRateHz = packetRate,
            bytesPerFrame = bytesPerFrame,
        )
        // Static requested feedback width.
        val feedbackWidthRequested = UsbIsoMath.feedbackWidthRequested(
            descriptorMaxPacketSize = spec.feedbackMaxPacketSize,
            // profile.usbSpeedClass, NOT spec.usbSpeedClass — the
            // same source NativeUsbByteSink :198 reads for its own
            // feedbackPacketSize fallback (the rule this replicates).
            speedClass = profile.usbSpeedClass,
            feedbackEndpointAddress = spec.feedbackEndpointAddress,
            // spec.syncType direct — feedbackWidthRequested takes
            // the typed SyncType enum, not native's raw ABI int;
            // the same field NativeUsbByteSink.open forwards to
            // native via toNativeSyncType().
            syncType = spec.syncType,
        )
        val transportConfig = TransportConfig(
            alternateSetting = profile.alternateSetting,
            endpointAddress = spec.endpointAddress,
            feedbackEndpointAddress = spec.feedbackEndpointAddress,
            feedbackMaxPacketSize = spec.feedbackMaxPacketSize,
            feedbackEndpointInterval = spec.feedbackEndpointInterval,
            usbSpeedClass = spec.usbSpeedClass,
            syncType = spec.syncType,
            maxPacketSize = spec.maxPacketSize,
            bytesPerFrame = bytesPerFrame,
            endpointInterval = profile.endpointInterval,
            packetRateHz = packetRate,
            nominalPacketLengthBytes = nominalPacketLength,
            feedbackWidthRequested = feedbackWidthRequested,
            // The dwell the session hands the native open, resolved by the session's own function.
            postSetInterfaceDelayMs = PacedStreamingSession.resolvePostSetInterfaceDelayMs(postSetInterfaceDelayOverrideMs),
        )

        val budget = TransportBudget.assemble(
            sampleRateHz = spec.sampleRateHz,
            channelCount = spec.channelCount,
            subslotSize = spec.subslotSize,
            packetRateHz = packetRate,
            pipelineDomain = PipelineDomain.DOP,
        )
        // The readout names the ring native will hold, by native's own sizing function.
        val heldReservoirBytes = NativeUsbByteSink.reservoirCapacityFor(
            budget.sampleRateHz, budget.bytesPerFrame, reservoirCapacityOverrideBytes ?: 0,
        )
        val configWithBudget = transportConfig.copy(budgetSummary = budget.diagnosticSummary(heldReservoirBytes))
        Log.i(TAG, "Budget (DoP): ${budget.diagnosticSummary(heldReservoirBytes)}")

        val sink = NativeUsbByteSink().apply {
            maxInflightMs = budget.maxInflightMs
            this.reservoirCapacityOverrideBytes = reservoirCapacityOverrideBytes ?: 0
            pipelineDomain = PipelineDomain.DOP.toNativeGainDomain()
            gainShiftBits = spec.payloadFormat.gainShiftBits()
        }
        val session = PacedStreamingSession(
            device = device,
            connection = connection,
            profile = profile,
            spec = spec,
            sink = sink,
            targetFrames = targetFrames,
            wakeLock = wakeLock,
            quirkProfile = quirkProfile,
            bitPerfect = true,
            pipelineDomain = PipelineDomain.DOP,
            clockRangeQuerySucceeded = clockRangeQuerySucceeded,
            scanBaselineRateHz = scanBaselineRateHz,
            postSetCurDelayOverrideMs = postSetCurDelayOverrideMs,
            postSetInterfaceDelayOverrideMs = postSetInterfaceDelayOverrideMs,
            setInterfaceRetryCountOverride = setInterfaceRetryCountOverride,
            forceIfaceResetOverride = forceIfaceResetOverride,
            budget = budget,
            dsdByteSource = dsdByteSource,
            dsdStreamInfo = dsdStreamInfo,
            runOnAc = runOnAc,
        )

        Log.i(TAG, "DoP session assembled: ${dsdRate.displayName}, " +
            "carrier=${spec.sampleRateHz}Hz, fidelity=LOSSLESS_PROCESSING")

        return SessionAssemblyResult(
            session = session,
            renderMetadata = renderMetadata,
            resamplerConfig = null,
            transportConfig = configWithBudget,
            transportBudget = budget,
        )
    }

    /**
     * Assemble a DSD Native session from settled truth.
     *
     * Raw 1-bit PDM bitstream delivered directly to the DAC's DSD-capable
     * alternate setting. No packing, no framing, no float conversion.
     *
     * Fidelity: [RenderFidelity.BIT_PERFECT] — raw DSD bitstream with
     * zero transformation. The purest signal path.
     *
     * Live: reached when [RegimeClassifier] has selected a native DSD alternate that the
     * [DsdCapabilityScanner] found in the DAC's descriptors (`nativeDsdRates`). The session shares
     * [assembleNativeWireSession] with [createModulatedDsdSession], which carries PCM the Engine
     * itself modulated to DSD on the same native wire.
     */
    fun createDsdNativeSession(
        device: UsbDevice,
        connection: UsbDeviceConnection,
        profile: DescriptorProfile,
        spec: StreamSpec,
        dsdByteSource: com.voxmachinaaudio.player.audio.dsd.DsdByteReader,
        dsdStreamInfo: DsdStreamInfo,
        dsdRate: DsdRate,
        targetFrames: Long,
        wakeLock: PowerManager.WakeLock? = null,
        quirkProfile: DeviceQuirkProfile = DeviceQuirkRegistry.DEFAULT,
        clockRangeQuerySucceeded: Boolean = true,
        scanBaselineRateHz: Int = spec.sampleRateHz,
        postSetCurDelayOverrideMs: Long? = null,
        reservoirCapacityOverrideBytes: Int? = null,
        postSetInterfaceDelayOverrideMs: Int? = null,
        setInterfaceRetryCountOverride: Int? = null,
        forceIfaceResetOverride: Boolean? = null,
        /** AC-interface claim funnel, threaded to
         * [PacedStreamingSession]. See its KDoc for the full contract.
         */
        runOnAc: AcFunnel = AcFunnel.PASSTHROUGH,
    ): SessionAssemblyResult {
        val renderMetadata = RenderTruth.DsdRender(
            dsdRateHz = dsdRate.bitRateHz,
            transportMode = DsdTransportMode.NATIVE,
            channelCount = spec.channelCount,
            outputSampleRateHz = spec.sampleRateHz,
            fidelity = RenderFidelity.BIT_PERFECT,
            pipelineDomain = PipelineDomain.DSD_NATIVE,
        )
        return assembleNativeWireSession(
            device = device,
            connection = connection,
            profile = profile,
            spec = spec,
            dsdByteSource = dsdByteSource,
            dsdStreamInfo = dsdStreamInfo,
            targetFrames = targetFrames,
            wakeLock = wakeLock,
            quirkProfile = quirkProfile,
            clockRangeQuerySucceeded = clockRangeQuerySucceeded,
            scanBaselineRateHz = scanBaselineRateHz,
            postSetCurDelayOverrideMs = postSetCurDelayOverrideMs,
            reservoirCapacityOverrideBytes = reservoirCapacityOverrideBytes,
            postSetInterfaceDelayOverrideMs = postSetInterfaceDelayOverrideMs,
            setInterfaceRetryCountOverride = setInterfaceRetryCountOverride,
            forceIfaceResetOverride = forceIfaceResetOverride,
            runOnAc = runOnAc,
            renderMetadata = renderMetadata,
            pipelineDomain = PipelineDomain.DSD_NATIVE,
            bitPerfect = true,
            integrityEligible = true,
            label = "DSD Native",
            fidelityLabel = "BIT_PERFECT",
            dsdRate = dsdRate,
        )
    }

    /**
     * Assemble a MODULATED DSD session from settled truth: PCM the
     * Engine modulated to DSD, on a native DSD wire. The sibling of [createDsdNativeSession]; both run
     * the ONE [assembleNativeWireSession], so the transport geometry cannot drift between them.
     *
     * What differs from the file-DSD native session, and ONLY that:
     * - fidelity is [RenderFidelity.DSD_MODULATED] and the session is NOT bit-perfect: the bits on the
     *   wire are the modulator's output, not the file's;
     * - the pipeline domain is [PipelineDomain.DSD_MODULATED] (integrity-ineligible by construction:
     *   there is no source CRC to witness and no HeadroomApplier is ever involved);
     * - there is no [DsdStreamInfo]: no DSD file exists, and none is fabricated;
     * - the render truth is [RenderTruth.ModulatedDsdRender], a sibling of [RenderTruth.DsdRender]
     *   that composes the wire with the PCM source and the modulator's own description. The wire's
     *   [DsdTransportMode] stays NATIVE, because the wire IS native DSD.
     *
     * @param modulated the unit's description of this (source, target) pair; headroom and the
     *   oversampling label in the render truth come from it, never from constants here.
     * @param sourceMeta the PCM source's truth.
     * @param reader the byte reader the session pulls (the swappable over the modulating pipeline).
     */
    fun createModulatedDsdSession(
        device: UsbDevice,
        connection: UsbDeviceConnection,
        profile: DescriptorProfile,
        spec: StreamSpec,
        reader: com.voxmachinaaudio.player.audio.dsd.DsdByteReader,
        modulated: com.voxmachinaaudio.player.audio.dsd.ModulatedStreamSpec,
        sourceMeta: com.voxmachinaaudio.player.audio.diagnostics.SourceMetadata,
        targetFrames: Long,
        wakeLock: PowerManager.WakeLock? = null,
        quirkProfile: DeviceQuirkProfile = DeviceQuirkRegistry.DEFAULT,
        clockRangeQuerySucceeded: Boolean = true,
        scanBaselineRateHz: Int = spec.sampleRateHz,
        postSetCurDelayOverrideMs: Long? = null,
        reservoirCapacityOverrideBytes: Int? = null,
        postSetInterfaceDelayOverrideMs: Int? = null,
        setInterfaceRetryCountOverride: Int? = null,
        forceIfaceResetOverride: Boolean? = null,
        runOnAc: AcFunnel = AcFunnel.PASSTHROUGH,
    ): SessionAssemblyResult {
        val wire = RenderTruth.DsdRender(
            dsdRateHz = modulated.target.bitRateHz,
            transportMode = DsdTransportMode.NATIVE,
            channelCount = spec.channelCount,
            outputSampleRateHz = spec.sampleRateHz,
            fidelity = RenderFidelity.DSD_MODULATED,
            pipelineDomain = PipelineDomain.DSD_MODULATED,
        )
        val renderMetadata = RenderTruth.ModulatedDsdRender(
            wire = wire,
            source = sourceMeta,
            headroomDb = modulated.headroomDb,
            oversampleStage = modulated.oversampleLabel,
            loopOrder = modulated.description.loopOrder,
            leadingDelayTrimmed = modulated.description.leadingDelayTrimmed,
        )
        return assembleNativeWireSession(
            device = device,
            connection = connection,
            profile = profile,
            spec = spec,
            dsdByteSource = reader,
            dsdStreamInfo = null,
            targetFrames = targetFrames,
            wakeLock = wakeLock,
            quirkProfile = quirkProfile,
            clockRangeQuerySucceeded = clockRangeQuerySucceeded,
            scanBaselineRateHz = scanBaselineRateHz,
            postSetCurDelayOverrideMs = postSetCurDelayOverrideMs,
            reservoirCapacityOverrideBytes = reservoirCapacityOverrideBytes,
            postSetInterfaceDelayOverrideMs = postSetInterfaceDelayOverrideMs,
            setInterfaceRetryCountOverride = setInterfaceRetryCountOverride,
            forceIfaceResetOverride = forceIfaceResetOverride,
            runOnAc = runOnAc,
            renderMetadata = renderMetadata,
            pipelineDomain = PipelineDomain.DSD_MODULATED,
            bitPerfect = false,
            integrityEligible = false,
            label = MODULATED_DSD_DISPLAY_NAME,
            fidelityLabel = "DSD_MODULATED",
            dsdRate = modulated.target,
        )
    }

    /**
     * The ONE assembly of a native-DSD-wire session (transport config, budget, sink, paced session),
     * shared by [createDsdNativeSession] and [createModulatedDsdSession]. Everything that differs
     * between the two families arrives as a parameter; nothing here branches on family.
     */
    private fun assembleNativeWireSession(
        device: UsbDevice,
        connection: UsbDeviceConnection,
        profile: DescriptorProfile,
        spec: StreamSpec,
        dsdByteSource: com.voxmachinaaudio.player.audio.dsd.DsdByteReader,
        dsdStreamInfo: DsdStreamInfo?,
        targetFrames: Long,
        wakeLock: PowerManager.WakeLock?,
        quirkProfile: DeviceQuirkProfile,
        clockRangeQuerySucceeded: Boolean,
        scanBaselineRateHz: Int,
        postSetCurDelayOverrideMs: Long?,
        reservoirCapacityOverrideBytes: Int?,
        postSetInterfaceDelayOverrideMs: Int?,
        setInterfaceRetryCountOverride: Int?,
        forceIfaceResetOverride: Boolean?,
        runOnAc: AcFunnel,
        renderMetadata: RenderTruth,
        pipelineDomain: PipelineDomain,
        bitPerfect: Boolean,
        integrityEligible: Boolean,
        label: String,
        fidelityLabel: String,
        dsdRate: DsdRate,
    ): SessionAssemblyResult {
        val bytesPerFrame = FrameMath.bytesPerFrame(spec.channelCount, spec.subslotSize)
        val packetRate = UsbIsoMath.packetRateHz(profile.endpointInterval, profile.usbSpeedClass)
        val nominalPacketLength = UsbIsoMath.nominalPacketLengthBytes(
            sampleRateHz = spec.sampleRateHz,
            packetRateHz = packetRate,
            bytesPerFrame = bytesPerFrame,
        )
        // Static requested feedback width.
        val feedbackWidthRequested = UsbIsoMath.feedbackWidthRequested(
            descriptorMaxPacketSize = spec.feedbackMaxPacketSize,
            // profile.usbSpeedClass, NOT spec.usbSpeedClass — the
            // same source NativeUsbByteSink :198 reads for its own
            // feedbackPacketSize fallback (the rule this replicates).
            speedClass = profile.usbSpeedClass,
            feedbackEndpointAddress = spec.feedbackEndpointAddress,
            // spec.syncType direct — feedbackWidthRequested takes
            // the typed SyncType enum, not native's raw ABI int;
            // the same field NativeUsbByteSink.open forwards to
            // native via toNativeSyncType().
            syncType = spec.syncType,
        )
        val transportConfig = TransportConfig(
            alternateSetting = profile.alternateSetting,
            endpointAddress = spec.endpointAddress,
            feedbackEndpointAddress = spec.feedbackEndpointAddress,
            feedbackMaxPacketSize = spec.feedbackMaxPacketSize,
            feedbackEndpointInterval = spec.feedbackEndpointInterval,
            usbSpeedClass = spec.usbSpeedClass,
            syncType = spec.syncType,
            maxPacketSize = spec.maxPacketSize,
            bytesPerFrame = bytesPerFrame,
            endpointInterval = profile.endpointInterval,
            packetRateHz = packetRate,
            nominalPacketLengthBytes = nominalPacketLength,
            feedbackWidthRequested = feedbackWidthRequested,
            // The dwell the session hands the native open, resolved by the session's own function.
            postSetInterfaceDelayMs = PacedStreamingSession.resolvePostSetInterfaceDelayMs(postSetInterfaceDelayOverrideMs),
        )

        val budget = TransportBudget.assemble(
            sampleRateHz = spec.sampleRateHz,
            channelCount = spec.channelCount,
            subslotSize = spec.subslotSize,
            packetRateHz = packetRate,
            pipelineDomain = pipelineDomain,
        )
        // The readout names the ring native will hold, by native's own sizing function.
        val heldReservoirBytes = NativeUsbByteSink.reservoirCapacityFor(
            budget.sampleRateHz, budget.bytesPerFrame, reservoirCapacityOverrideBytes ?: 0,
        )
        val configWithBudget = transportConfig.copy(budgetSummary = budget.diagnosticSummary(heldReservoirBytes))
        Log.i(TAG, "Budget ($label): ${budget.diagnosticSummary(heldReservoirBytes)}")

        val sink = NativeUsbByteSink().apply {
            maxInflightMs = budget.maxInflightMs
            this.reservoirCapacityOverrideBytes = reservoirCapacityOverrideBytes ?: 0
            this.pipelineDomain = pipelineDomain.toNativeGainDomain()
            gainShiftBits = spec.payloadFormat.gainShiftBits()
            this.integrityEligible = integrityEligible
            integrityCheckpointInterval = budget.framesPerChunk * bytesPerFrame
        }
        val session = PacedStreamingSession(
            device = device,
            connection = connection,
            profile = profile,
            spec = spec,
            sink = sink,
            targetFrames = targetFrames,
            wakeLock = wakeLock,
            quirkProfile = quirkProfile,
            bitPerfect = bitPerfect,
            pipelineDomain = pipelineDomain,
            clockRangeQuerySucceeded = clockRangeQuerySucceeded,
            scanBaselineRateHz = scanBaselineRateHz,
            postSetCurDelayOverrideMs = postSetCurDelayOverrideMs,
            postSetInterfaceDelayOverrideMs = postSetInterfaceDelayOverrideMs,
            setInterfaceRetryCountOverride = setInterfaceRetryCountOverride,
            forceIfaceResetOverride = forceIfaceResetOverride,
            budget = budget,
            dsdByteSource = dsdByteSource,
            dsdStreamInfo = dsdStreamInfo,
            runOnAc = runOnAc,
        )

        Log.i(TAG, "$label session assembled: ${dsdRate.displayName}, " +
            "fidelity=$fidelityLabel")

        return SessionAssemblyResult(
            session = session,
            renderMetadata = renderMetadata,
            resamplerConfig = null,
            transportConfig = configWithBudget,
            transportBudget = budget,
        )
    }
}

/**
 * Pure phase-0 channel-transform stage
 * composition for [SessionFactory.createSession]'s FLOAT session-build path.
 *
 * Maps each channel-shape [TransformationRequirement] present in
 * [channelTransforms] to its corresponding [DspStage]:
 * [TransformationRequirement.DUPLICATE_MONO_TO_STEREO] → [DspStage.MONO_TO_STEREO],
 * [TransformationRequirement.DOWNMIX_TO_STEREO] → [DspStage.DOWNMIX_TO_STEREO],
 * [TransformationRequirement.FOLD_TO_MONO] → [DspStage.STEREO_TO_MONO_FOLD].
 * `SourceAdmissionPolicy` never emits both requirements for the same source
 * (mono fan-out and multichannel downmix are mutually exclusive admission
 * outcomes — a source is either 1ch or >2ch, never both), but this function
 * does not itself enforce that exclusivity; it is a pure mapping over
 * whatever requirements the caller supplies.
 *
 * Extracted as a top-level internal function (see [computeApplyEqInChain]) so the composition can be
 * exercised by unit tests without a full [SessionFactory.createSession]
 * harness (`createSession` requires live USB descriptors and is never
 * invoked in unit tests, so the FLOAT path's composition is tested through this function). See [WitnessedDownmixG1Test].
 *
 * The INTEGER path (`createIntegerSession`) does NOT call this function —
 * `DOWNMIX_TO_STEREO` cannot reach the integer path (type system: no
 * byte-domain downmix class exists; caller discipline:
 * `SessionCreationDispatcher`'s integer eligibility gate requires
 * channel-count equality or mono). That path keeps its
 * inline `if (channelTransforms.contains(DUPLICATE_MONO_TO_STEREO))`
 * branch unchanged.
 */
internal fun channelTransformStages(channelTransforms: List<TransformationRequirement>): List<DspStage> =
    buildList {
        if (channelTransforms.contains(TransformationRequirement.DUPLICATE_MONO_TO_STEREO)) {
            add(DspStage.MONO_TO_STEREO)
        }
        if (channelTransforms.contains(TransformationRequirement.DOWNMIX_TO_STEREO)) {
            add(DspStage.DOWNMIX_TO_STEREO)
        }
        if (channelTransforms.contains(TransformationRequirement.FOLD_TO_MONO)) {
            add(DspStage.STEREO_TO_MONO_FOLD)
        }
    }
