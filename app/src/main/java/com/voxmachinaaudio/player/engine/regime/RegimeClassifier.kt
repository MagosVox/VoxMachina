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

package com.voxmachinaaudio.player.engine.regime

import com.voxmachinaaudio.player.audio.DescriptorProfile
import com.voxmachinaaudio.player.audio.PayloadFormat
import com.voxmachinaaudio.player.audio.StreamSpec
import com.voxmachinaaudio.player.audio.UsbIsoMath
import com.voxmachinaaudio.player.audio.device.DeviceQuirkProfile
import com.voxmachinaaudio.player.audio.device.DeviceQuirkRegistry
import com.voxmachinaaudio.player.audio.device.DsdTransportOverride
import com.voxmachinaaudio.player.audio.device.effectiveDsdTransportOverride
import com.voxmachinaaudio.player.audio.dsd.DsdCapabilityScanner
import com.voxmachinaaudio.player.audio.dsd.DsdModulatorSupport
import com.voxmachinaaudio.player.audio.dsd.DsdRate
import com.voxmachinaaudio.player.audio.source.SourceEncoding
import com.voxmachinaaudio.player.audio.source.SourceFormat
import com.voxmachinaaudio.player.audio.transform.ChannelLayout
import com.voxmachinaaudio.player.audio.transform.DownmixSupport
import com.voxmachinaaudio.player.common.FidelityPolicy
import com.voxmachinaaudio.player.common.WideOutputTarget
import com.voxmachinaaudio.player.common.honoursDsdTransportOverride

/**
 * Unified entry point for transport regime selection.
 *
 * Composes admission filtering and policy-governed ranking into a
 * single deterministic pipeline. Two-phase: admit → rank.
 * Never returns null. Never throws.
 * Zero candidates → [RegimeSelection.Rejected] with named reason.
 *
 * Charter Laws:
 * - I.1 (Build for truth): reject unsupported sources explicitly.
 *   Declare transformations explicitly. Fail at the seam that failed.
 * - I.2 (Policy precedes runtime): regime settled before streaming begins.
 * - I.7 (Diagnostics are part of the design): selectionLog carries
 *   full admission + ranking reasoning for every classify() call.
 * - B1 (Admission explicit): admitted / requires transformation / rejected.
 * - B2 (Reasons named): [TrackRejectionReason] enum, never string.
 * - B3 (Policy output carries truth): [RegimeSelection] carries enough to act.
 * - E2 (Transport is not policy): classifier does not reach into session internals.
 * - E3 (Open-time truth logged): alt, bitResolution, subslot, payloadFormat logged.
 * - VI.1 (No silent fallback): zero candidates → Rejected, never silent degradation.
 * - VI.6 (No transport guesswork): no inferred altsetting truth.
 *
 * Pure Kotlin. No Android dependencies. JVM-testable.
 */
object RegimeClassifier {

    /**
     * Classify profiles into a regime selection outcome.
     *
     * @param profiles All descriptor profiles from the scanner.
     * @param requestedSampleRateHz Target sample rate.
     * @param requestedChannelCount Target channel count. For mono PCM sources, callers pass
     *   the source channel count (1) and the classifier derives the effective transport channel
     *   count internally via the profile list (see `effectiveChannelCount` derivation inside
     *   [classify]). For non-mono sources the parameter meaning is unchanged: the requested
     *   count is used directly as the transport channel count.
     * @param policy Active fidelity policy.
     * @param quirkProfile Device quirk profile (blacklist, stable rates).
     * @param sourceFormat Source format for SOURCE_MATCHING/BIT_PERFECT.
     * Wide-ness is read once, as `isWide(userPolicy)`: the listener's policy. It equals `policy == WIDE` because the stamped `policy`
     * stays equal to `userPolicy` for WIDE (the only coercion, BIT_PERFECT to SOURCE_MATCHING, never touches it).
     *
     * @return [RegimeSelection.Selected] or [RegimeSelection.Rejected] — never null.
     */
    fun classify(
        profiles: List<DescriptorProfile>,
        requestedSampleRateHz: Int,
        requestedChannelCount: Int,
        policy: FidelityPolicy = FidelityPolicy.WIDE,
        quirkProfile: DeviceQuirkProfile = DeviceQuirkRegistry.DEFAULT,
        sourceFormat: SourceFormat? = null,
        codecClass: com.voxmachinaaudio.player.common.CodecClass? = null,
        dacDsdProfile: DsdCapabilityScanner.DacDsdProfile? = null,
        dsdOverride: DsdTransportOverride = DsdTransportOverride.DEFAULT,
        /**
         * The `MODULATED_DSD` creed's target DSD rate: the LIVE
         * rate the caller reads from the engine, exactly as [dsdOverride] is the live override.
         * Read ONLY by the creed's PCM arm; every other policy and every DSD-file source ignores it.
         * Null under the creed is a caller defect and is refused typed (never defaulted to a rate
         * the listener did not choose).
         */
        modulatedTargetRate: DsdRate? = null,
        /** Coherent desired next-track pair captured once by the pipeline attempt's owner. */
        wideOutputTarget: WideOutputTarget = WideOutputTarget.AUTO,
        /** The listener's policy, retained across temporary classifier-policy coercion. */
        userPolicy: FidelityPolicy = policy,
        /** The connection's refused provisional rates: a refused Wide rate resolves Auto (see [resolveWideOutputPair]). */
        refusedRatesHz: Set<Int> = emptySet(),
        /**
         * The scan-time baseline rate Wide Auto resolves to ([resolveWideOutputPair]). A PCM source passes it as
         * [requestedSampleRateHz] already; a DSD source cannot (its requested rate is its own), so the DSD callers
         * pass it here. Null = unknown: a PCM source falls back to [requestedSampleRateHz], and a DSD source under
         * Wide has no pair to be conformed to and is refused [TrackRejectionReason.WIDE_NO_PCM_OUTPUT].
         */
        scanBaselineRateHz: Int? = null,
    ): RegimeSelection {
        val log = mutableListOf<String>()

        // DSD sources bypass PCM admission entirely. The DsdRegimeRouter determines
        // the transport path (Native/DoP/PCM decimation) based on policy and DAC caps.
        if (sourceFormat != null && sourceFormat.encoding == SourceEncoding.DSD) {
            return classifyDsd(
                sourceFormat = sourceFormat,
                profiles = profiles,
                requestedChannelCount = requestedChannelCount,
                policy = policy,
                quirkProfile = quirkProfile,
                dacDsdProfile = dacDsdProfile,
                dsdOverride = dsdOverride,
                wideOutputTarget = wideOutputTarget,
                userPolicy = userPolicy,
                refusedRatesHz = refusedRatesHz,
                scanBaselineRateHz = scanBaselineRateHz,
                log = log,
            )
        }

        // Placed beside classifyDsd so EVERY live-policy caller (dispatcher, queue bridge,
        // prewarm builders, immediate-cut door) is covered once: under the creed no PCM source is
        // ever ranked onto a PCM alternate.
        if (policy == FidelityPolicy.MODULATED_DSD) {
            return classifyModulatedPcm(
                sourceFormat = sourceFormat,
                profiles = profiles,
                policy = policy,
                dacDsdProfile = dacDsdProfile,
                modulatedTargetRate = modulatedTargetRate,
                log = log,
            )
        }

        // Wide: the output pair is resolved at ONE function for every source - a PCM source and the
        // DSD-to-PCM re-entry alike. A PCM caller's requested rate IS the scan baseline.
        val widePair = if (isWide(userPolicy)) {
            resolveWideOutputPair(wideOutputTarget, scanBaselineRateHz ?: requestedSampleRateHz, refusedRatesHz)
        } else null
        val requestedSampleRateHz = widePair?.rateHz ?: requestedSampleRateHz
        val effectiveDepthBits = widePair?.depthBits
        val wideConsumed = if (widePair != null) {
            wideConsumedAxes(target = wideOutputTarget, refusedRatesHz = refusedRatesHz)
        } else WideConsumedAxes.NONE
        if (isWide(userPolicy) && wideOutputTarget != WideOutputTarget.AUTO) {
            log.add("Wide target: desired=$wideOutputTarget; effective PCM rate=${requestedSampleRateHz}Hz, " +
                "depth=${effectiveDepthBits ?: "Auto"}")
        }

        // Under Wide every source plays on ONE wire at the Wide pair (stereo; mono on a DAC with no stereo alternate) - mono fanned out or stereo folded, 3.0 and
        // 5.1 mixed down at session build (PCM, and DSD after decimation: the re-entry below lands here too). A
        // layout with no stereo mixdown is refused typed before admission, never admitted wrongly.
        // Discriminator: this rule and the stereo count in [resolveEffectiveChannelCount] act only on the
        // RUNTIME Wide classify, `scanBaselineRateHz != null` - every runtime site supplies the baseline; the scan
        // probe (UsbConnectionManager) never does and classifies exactly as before, so the scan spec is unchanged.
        val wideStereoRule = widePair != null && scanBaselineRateHz != null
        if (wideStereoRule && sourceFormat != null &&
            sourceFormat.channelCount != 1 && sourceFormat.channelCount != 2 &&
            !hasStereoMixdown(sourceFormat.channelCount, sourceFormat.channelLayout)
        ) {
            log.add("Wide: ${sourceFormat.channelCount} channels have no stereo mixdown - rejected")
            return RegimeSelection.Rejected(
                reason = TrackRejectionReason.WIDE_NO_STEREO_MIXDOWN,
                policy = policy,
                candidateCount = profiles.size,
                selectionLog = log,
            )
        }

        // A saved Wide pair that loses its witness is treated exactly as
        // the existing no-longer-admissible pair, so an alternate whose channel count the scanner assumed is
        // not a candidate while the target names an axis this source consumes (a PCM source, or the DSD-to-PCM
        // fallback at the Wide depth / the Wide rate). The same predicates the door and picker use
        // ([wideConsumedAxes], [wideProfileIsWitnessed]); Auto Wide, every other policy and DSD transport
        // keep every alternate. Only the Wide paths report candidateProfiles.size; the other sites keep the raw
        // profiles.size as diagnostic counts.
        val candidateProfiles = if (wideConsumed.any) profiles.filter(::wideProfileIsWitnessed) else profiles

        log.add("Admission: ${candidateProfiles.size} candidates evaluated")

        // Call sites pass sourceFormat.channelCount (1 for mono) as requestedChannelCount —
        // truthful about the source, but Stage 4 admission compares this against
        // profile.channelCount. Resolution rules:
        //   - DAC has at least one ADMISSION-VIABLE 1ch alt → keep effectiveChannelCount=1
        //     (passthrough / prefer-mono). Stage 4 admits 1ch alts; stereo alts are excluded.
        //     Regime ranking handles the admitted 1ch pool. No transform applied at session build.
        //   - DAC has no admission-viable 1ch alt → remap to effectiveChannelCount=2.
        //     Stage 4 admits stereo alts (channelCount=2) and UAC2 unspecified alts
        //     (channelCount=0). MonoToStereo fan-out is applied at session build via
        //     SourceAdmissionPolicy → TransformationFactory.
        //
        // "Admission-viable" means the 1ch alt would survive ALL non-channel admission stages
        // (blacklist, format type, sample rate, packer, packet geometry, resource budget) at
        // the requested rate/quirk profile. A bare presence check (`profiles.any { it.channelCount == 1 }`)
        // is insufficient: a 1ch alt at a wrong rate, in a blacklist, with an unknown packer,
        // or with packet geometry exceeding maxPacketSize would commit the classifier to 1ch
        // and then fail admission, leaving the 2ch fallback path unexercised. The viability
        // pre-pass admits the 1ch-filtered subset under requestedChannelCount=1 and consults
        // the result.
        //
        // channelCount=0 (UAC2 "unspecified") is not treated as explicit mono capability —
        // unspecified means the descriptor does not declare a channel count; it does not mean
        // the DAC can transport 1ch. The 1ch pre-pass therefore filters strictly on
        // `channelCount == 1`, excluding `channelCount == 0` from the viability check.
        //
        // Note: this derivation fires inside the PCM path only. classifyDsd() is a separate
        // method with its own requestedChannelCount parameter. DSD mono sources that fall
        // through to PCM re-entry (PcmFallback branch) inherit this derivation on the
        // recursive classify() call — intentional. The recursive call presents a synthetic
        // mono PCM source to the classifier, which then resolves the effective transport
        // channel count via the same admission-viability predicate. DSD mono on a
        // stereo-only PCM-only DAC therefore correctly yields effectiveChannelCount=2 and
        // MonoToStereo applied to the decimated PCM stream at session build.
        //
        // Under the runtime Wide classify (`wideStereoRule`) the mono preference is
        // suppressed and the effective count is the wire count for EVERY source count: each source is conformed to the
        // Wide wire (stereo, or mono on a DAC with no stereo alternate: [wideWireChannelCount]) before the swappable, so the classifier's channel count and the
        // source's own channel count (e.g. 6) differ by design.
        // The Wide wire is keyed to the DAC: it reads the UNFILTERED [profiles], whatever [pool] the
        // admission below runs over.
        fun resolveEffectiveChannelCount(pool: List<DescriptorProfile>): Int = if (wideStereoRule) {
            wideWireChannelCount(profiles, requestedSampleRateHz, quirkProfile)
        } else if (
            sourceFormat != null &&
            sourceFormat.channelCount == 1 &&
            requestedChannelCount == 1
        ) {
            val mono1chProfiles = pool.filter {
                it.channelCount == 1 && (!wideConsumed.depth || it.bitResolution == effectiveDepthBits)
            }
            val viable1ch = mono1chProfiles.isNotEmpty() &&
                RegimeAdmissionFilter.admit(
                    profiles = mono1chProfiles,
                    requestedSampleRateHz = requestedSampleRateHz,
                    requestedChannelCount = 1,
                    quirkProfile = quirkProfile,
                ).admitted.isNotEmpty()
            if (viable1ch) 1 else 2
        } else {
            requestedChannelCount
        }
        val effectiveChannelCount = resolveEffectiveChannelCount(candidateProfiles)

        if (wideStereoRule) log.add("Wide: wire $effectiveChannelCount channels")
        if (effectiveChannelCount != requestedChannelCount) {
            if (wideStereoRule) {
                log.add("Wide: requestedChannelCount $requestedChannelCount → $effectiveChannelCount (source conformed to the Wide wire)")
            } else {
                log.add("Mono source: no admission-viable 1ch profile — requestedChannelCount $requestedChannelCount → $effectiveChannelCount (MonoToStereo at session build)")
            }
        }

        val admissionResult = RegimeAdmissionFilter.admit(
            profiles = candidateProfiles,
            requestedSampleRateHz = requestedSampleRateHz,
            requestedChannelCount = effectiveChannelCount,
            quirkProfile = quirkProfile,
        )

        if (admissionResult.rejectionReason != null || admissionResult.excluded > 0) {
            logExclusions(candidateProfiles, admissionResult, quirkProfile, requestedSampleRateHz, effectiveChannelCount, log)
        }

        log.add("Admission: ${admissionResult.admitted.size} candidates admitted, ${admissionResult.excluded} excluded")

        if (admissionResult.rejectionReason != null) {
            // When the witness filter removed alternates and admission over
            // the whole set would have admitted something, the Wide target's witness gate caused this rejection.
            // It is the saved pair no longer admissible, never the DAC's hardware (NO_SAMPLE_RATE_MATCH et al.).
            val witnessGateCaused = candidateProfiles.size < profiles.size &&
                RegimeAdmissionFilter.admit(
                    profiles = profiles,
                    requestedSampleRateHz = requestedSampleRateHz,
                    requestedChannelCount = resolveEffectiveChannelCount(profiles),
                    quirkProfile = quirkProfile,
                ).let { it.rejectionReason == null && it.admitted.isNotEmpty() }
            if (witnessGateCaused) {
                log.add("Wide witness gate: admission rejected ${admissionResult.rejectionReason} over the " +
                    "${candidateProfiles.size} witnessed candidate(s); the ${profiles.size} unfiltered alternates " +
                    "would have admitted - refusing as the Wide target conflict")
            }
            return RegimeSelection.Rejected(
                reason = if (witnessGateCaused) TrackRejectionReason.WIDE_OUTPUT_TARGET_CONFLICT
                    else wideRejectionReason(wideStereoRule, admissionResult.rejectionReason),
                policy = policy,
                candidateCount = if (witnessGateCaused) candidateProfiles.size else profiles.size,
                selectionLog = log,
            )
        }

        if (sourceFormat != null) {
            log.add("Source: ${sourceFormat.sampleRateHz}Hz/${sourceFormat.sourceBitDepth}bit/${sourceFormat.channelCount}ch")
        }

        val rankingCandidates = if (policy == FidelityPolicy.BIT_PERFECT) {
            // Lossless allowlist (charter.B1/B2/B3): BIT_PERFECT is only lawful for verified lossless codecs.
            // Lossy codecs produce reconstructed approximations — no bit-perfect delivery is possible.
            // UNCOMPRESSED (raw PCM) qualifies. UNKNOWN and LOSSY are rejected.
            val losslessAllowed = codecClass == com.voxmachinaaudio.player.common.CodecClass.LOSSLESS ||
                codecClass == com.voxmachinaaudio.player.common.CodecClass.UNCOMPRESSED
            if (!losslessAllowed) {
                val reason = if (codecClass == null) "no codec class" else "codec class $codecClass"
                log.add("BIT_PERFECT: rejected — $reason (only LOSSLESS/UNCOMPRESSED allowed)")
                return RegimeSelection.Rejected(
                    reason = TrackRejectionReason.LOSSY_NOT_BIT_PERFECT,
                    policy = policy,
                    candidateCount = profiles.size,
                    selectionLog = log,
                )
            }
            if (sourceFormat == null) {
                log.add("BIT_PERFECT: no source format — rejected")
                return RegimeSelection.Rejected(
                    reason = TrackRejectionReason.NO_EXACT_REGIME,
                    policy = policy,
                    candidateCount = profiles.size,
                    selectionLog = log,
                )
            }
            // Consistency: requested params must match source
            if (requestedSampleRateHz != sourceFormat.sampleRateHz) {
                log.add("BIT_PERFECT: rate mismatch (requested=$requestedSampleRateHz, source=${sourceFormat.sampleRateHz})")
                return RegimeSelection.Rejected(
                    reason = TrackRejectionReason.NO_EXACT_REGIME,
                    policy = policy,
                    candidateCount = profiles.size,
                    selectionLog = log,
                )
            }
            // The `effectiveChannelCount` derivation (above the admission call) activates
            // MonoToStereo for ALL policies when the DAC has no admission-viable 1ch profile
            // (a 1ch alt that would survive every non-channel admission stage — blacklist,
            // format type, rate, packer, packet geometry, resource budget — at the requested
            // rate and quirk profile). Mere presence of a 1ch alt is insufficient; the alt must
            // be admission-viable. This is structural — it flows through `StreamSpec.channelCount
            // → SourceAdmissionPolicy → TransformationFactory`.
            //
            // The BIT_PERFECT block below is the POLICY-SPECIFIC PERMISSIVE GATE: it asks
            // [integerBypassChannelsAdmit] (the channel rule of the shared integer-bypass core, the one
            // spelling the build and the prewarm side also use) to confirm the mono→stereo fan-out is
            // doctrinally legal under BIT_PERFECT (bijective per channel, no arithmetic). The gate does not
            // activate the transform — admission already routed it via effectiveChannelCount=2.
            //
            // The integer bypass note ("float pipeline path — integer bypass self-rejects") applies
            // ONLY FOR THE BIT_PERFECT PATH where integer bypass is attempted:
            // PlaybackEngine.tryCreateIntegerSessionFromContext self-rejects the channel mismatch
            // and falls through to float. Under WIDE/SOURCE_MATCHING, float is always used.
            //
            // The final fidelity tier is computed by RenderFidelityComputer from the resolved
            // transform chain — LOSSLESS_PROCESSING for all float paths regardless of output
            // bit depth, because PcmPacker always performs a float→int quantization step.
            // The badge confesses the actual tier; no silent degradation.
            //
            // See Codex Entry XXI "On Losslessness" § stage classification
            // table row "Mono → Stereo fan-out | BP | Permissive: duplicate
            // L to R, no arithmetic, strictly bijective per channel".
            if (!integerBypassChannelsAdmit(sourceFormat.channelCount, effectiveChannelCount)) {
                log.add("BIT_PERFECT: channel mismatch (requested=$effectiveChannelCount, source=${sourceFormat.channelCount})")
                return RegimeSelection.Rejected(
                    reason = TrackRejectionReason.NO_EXACT_REGIME,
                    policy = policy,
                    candidateCount = profiles.size,
                    selectionLog = log,
                )
            }
            if (monoDupeFanOut(sourceFormat.channelCount, effectiveChannelCount)) {
                log.add("BIT_PERFECT: MONO_DUPE_PERMISSIVE — mono→stereo fan-out admitted (source=1ch, target=2ch)")
            }
            // Faithful Container family (WL-FC1 / WL-FC1b / WL-FC2):
            // BIT_PERFECT admits five structural transport classes, all satisfying the
            // same two-property test as the Mono Dupe fan-out above:
            // (1) sample-value preservation — audible bits reach the DAC
            // byte-identical to the source, no arithmetic alteration; (2) format-class
            // preservation — PCM source → PCM wire → PCM DAC, no class crossing.
            //
            // CLASS 1 — Tight-pack: bitResolution == sourceBitDepth AND
            // subslotSize == sourceBitDepth/8. The polite-spec path (TC44Grip, UGREEN CM720).
            //
            // CLASS 2 — 24-in-32 container expansion (Case A, WL-FC1): sourceBitDepth == 24
            // AND DAC bitResolution == 24 AND subslotSize == 4 AND inferred payload format is
            // S24_IN_32 (MSB-justified per UAC2 §2.3.1.7.1). Spec-compliant DAC path.
            // The wire shape is [0x00, b0, b1, b2] — strictly bijective: S → (S << 8) with
            // inverse word >> 8. No information loss. Sample values are byte-identical to
            // source once the zero-pad byte at position 0 is stripped. The receiving DAC
            // interprets the 32-bit container through its native PCM audio engine — no class
            // reconstitution stage. Doctrinally identical class to Mono Dupe.
            //
            // CLASS 3 — 24-in-32 container-width-reporting DAC (Case B, WL-FC1b): sourceBitDepth
            // == 24 AND DAC bitResolution == 32 AND subslotSize == 4. Admitted for DAC firmware
            // that reports bBitResolution=32 (the container width) rather than the UAC2 §2.3.1.7.1
            // spec-mandated bBitResolution=24 (the effective bit depth). The Q13 is the primary
            // example. The wire shape [0x00, b0, b1, b2] is IDENTICAL to Class 2 — the DAC chip
            // reads the upper 24 bits of the 32-bit container and outputs 24-bit audio. Audio
            // result is bit-identical to Class 2. The admission predicate fires on source bit-depth
            // (24) as the load-bearing guard — it does NOT distinguish container-width-reporting
            // DACs from genuinely-32-bit-capable DACs; both produce identical audio for a 24-bit
            // source. Case B does NOT consult bitMismatch (which would be true, 32 != 24); the
            // disjunction means Case B fires precisely when WL-FC1 Case A would refuse on bitMismatch.
            // A two-seam effective-format correction makes downstream
            // code route Case B traffic through the integer-passthrough path correctly:
            //   Seam 1 (candidate-level): candidate.payloadFormat rewritten to S24_IN_32 before
            //     ranking (below). The candidate's profile.bitResolution=32 is preserved unchanged.
            //   Seam 2 (construction-site): TransportRegime.bitResolution and StreamSpec.bitResolution
            //     overridden to 24 at the TransportRegime/StreamSpec build block. descriptorBitDepth
            //     is PRESERVED at winner.profile.bitResolution (32) for diag.Dev1 compliance.
            //
            // CLASS 4 — 16-in-24 tight-pack-shaped container (Case C, WL-FC2): sourceBitDepth
            // == 16 AND DAC bitResolution == 24 AND subslotSize == 3. Wire emits
            // [0x00, lo, hi] — 3-byte subslot, 16 effective bits MSB-justified per
            // UAC2 §2.3.1.7.1. Seam 1 rewrites payloadFormat S24_3LE→S16_IN_S24_3LE;
            // Seam 2 overrides bitResolution 24→16.
            //
            // CLASS 5 — 16-in-4-byte-subslot (Case D, WL-FC2): sourceBitDepth == 16 AND
            // DAC bitResolution ∈ {24, 32} AND subslotSize == 4. Wire emits [0x00, 0x00, lo, hi]
            // — 4-byte subslot, 16 effective bits MSB-justified. Descriptor-bitResolution-agnostic:
            // wire byte layout is identical whether descriptor declares 24 (S24_IN_32-mapped) or 32
            // (S32_LE-mapped). Seam 1 rewrites payloadFormat →S16_IN_4BYTE_SUBSLOT; Seam 2 overrides
            // bitResolution →16. descriptorBitDepth preserved for diag.Dev1.
            //
            // 16-in-32 is admitted for Classes 4 and 5 (WL-FC2). 8-in-N remains deferred.
            //
            // WHY DoP IS NOT A PRECEDENT FOR THESE CLASSES: DoP (DSD-over-PCM) carries a DSD
            // source inside a PCM-shaped wire, crossing the PCM/DSD class boundary. The
            // receiving DAC's PCM engine processes DoP samples through PCM clocking before
            // the DoP-unwrap stage. That is a class-crossing transport — it fails the
            // format-class-preservation property. DoP is explicitly NOT admitted under
            // BIT_PERFECT policy and is NOT the doctrinal basis for classes 2/3/4/5 above.
            // Container expansion is licensed by the format-class-preserving + bijective
            // two-property test only.
            //
            // The four-clause conjunction in isContainerExpansionPermissiveCaseA is intentional
            // defense-in-depth: the payloadFormat == S24_IN_32 guard ensures that if the
            // inference table ever introduces an S16_IN_32 mapping, 16-in-32 is not silently
            // admitted under the 24-bit doctrine. Case B's sourceBitDepth==24 clause prevents
            // 16-bit sources from leaking into the 24-bit cases. Cases C and D are similarly
            // guarded by their own sourceBitDepth==16 clauses.
            //
            // Wire-shaping is performed by BytePassthroughFormatter (the INTEGER_PASSTHROUGH
            // path). BytePassthroughFormatter handles S16_IN_S24_3LE and S16_IN_4BYTE_SUBSLOT
            // with explicit MSB-justified arms (WL-FC2 additions).
            val expectedSubslotSize = sourceFormat.sourceBitDepth / 8
            val eligible = admissionResult.admitted.mapNotNull { candidate ->
                val bitMismatch = candidate.profile.bitResolution != sourceFormat.sourceBitDepth
                val subslotMismatch = candidate.profile.subslotSize != expectedSubslotSize

                // WL-FC1 Case A — spec-compliant container expansion. Source bit-depth must equal DAC bitResolution AND be 24, DAC subslotSize
                // must be 4, AND inferred payload format must be S24_IN_32 (defense-in-depth against
                // future drift in the inference table). 8-in-32 and bit-depth-widening are out of scope (WL-FC1);
                // 16-in-32 is admitted by Cases C and D (WL-FC2).
                val isContainerExpansionPermissiveCaseA =
                    !bitMismatch &&
                    sourceFormat.sourceBitDepth == 24 &&
                    candidate.profile.subslotSize == 4 &&
                    candidate.payloadFormat == PayloadFormat.S24_IN_32

                // WL-FC1b Case B — container-width-reporting DAC OR legitimately 32-bit-capable alt
                // with a 24-bit source. The sourceBitDepth == 24
                // clause is the load-bearing source-driven guard. bitResolution == 32 AND subslotSize
                // == 4 describes both container-width-reporting DACs (descriptor lies) AND genuinely
                // 32-bit-capable alts playing 24-bit content (descriptor is spec-compliant). Wire
                // shape is identical in both sub-cases: [0x00, b0, b1, b2] MSB-justified.
                // Case B does NOT fire when sourceBitDepth != 24.
                val isContainerExpansionPermissiveCaseB =
                    sourceFormat.sourceBitDepth == 24 &&
                    candidate.profile.bitResolution == 32 &&
                    candidate.profile.subslotSize == 4

                // WL-FC2 Case C — 16-in-24 tight-pack-shaped container.
                // sourceBitDepth==16 AND bitResolution==24 AND subslotSize==3.
                // Wire: [0x00, lo, hi] — 3-byte subslot, 16 effective bits MSB-justified.
                // UAC2 §2.3.1.7.1 spec-mandated transport for sub-resolution sources.
                // Case C fires only when sourceBitDepth==16, preventing accidental cross-case
                // admission with Case A (which requires sourceBitDepth==24).
                val isContainerExpansionPermissiveCaseC =
                    sourceFormat.sourceBitDepth == 16 &&
                    candidate.profile.bitResolution == 24 &&
                    candidate.profile.subslotSize == 3

                // WL-FC2 Case D — 16-in-4-byte-subslot, descriptor-bitResolution-agnostic
                // sourceBitDepth==16 AND bitResolution∈{24,32} AND
                // subslotSize==4. Wire: [0x00, 0x00, lo, hi] — byte-identical regardless of
                // whether descriptor declares bitResolution=24 or bitResolution=32.
                // The sourceBitDepth==16 and subslotSize==4 clauses together distinguish Case D
                // from Case B (which requires sourceBitDepth==24) and from tight-pack (subslotSize==2
                // for 16-bit).
                val isContainerExpansionPermissiveCaseD =
                    sourceFormat.sourceBitDepth == 16 &&
                    (candidate.profile.bitResolution == 24 || candidate.profile.bitResolution == 32) &&
                    candidate.profile.subslotSize == 4

                val admitted = (!bitMismatch && !subslotMismatch) ||
                    isContainerExpansionPermissiveCaseA ||
                    isContainerExpansionPermissiveCaseB ||
                    isContainerExpansionPermissiveCaseC ||
                    isContainerExpansionPermissiveCaseD

                if (!admitted) {
                    if (bitMismatch) {
                        log.add("BIT_PERFECT: Alt ${candidate.profile.alternateSetting} eliminated " +
                            "(bitResolution ${candidate.profile.bitResolution} != sourceBitDepth ${sourceFormat.sourceBitDepth})")
                    } else if (subslotMismatch) {
                        log.add("BIT_PERFECT: Alt ${candidate.profile.alternateSetting} eliminated " +
                            "(subslotSize ${candidate.profile.subslotSize} != expected ${expectedSubslotSize}; " +
                            "container expansion not licensed for sourceBitDepth=${sourceFormat.sourceBitDepth} " +
                            "or payloadFormat=${candidate.payloadFormat} — see WL-FC1/WL-FC1b/WL-FC2)")
                    }
                    null
                } else if (isContainerExpansionPermissiveCaseB) {
                    // Case B: synthesise corrected candidate before ranking — payloadFormat ONLY.
                    // The candidate's profile (descriptor truth, profile.bitResolution=32) is
                    // preserved unchanged — TransportRegimeCandidate's data model carries only
                    // profile + payloadFormat; effective bit-depth has no candidate-level slot.
                    // The bit-resolution override is the second
                    // seam, applied at the TransportRegime/StreamSpec construction site below.
                    // Seam 1 effect: payloadFormat corrected from inferred S32_LE → S24_IN_32
                    // for this Case B candidate before ranking. bitResolution override is Seam 2
                    // (construction site). WL-FC1b.
                    log.add("BIT_PERFECT: CONTAINER_EXPANSION_PERMISSIVE — " +
                        "Alt ${candidate.profile.alternateSetting} admitted (24-in-32 MSB-justified, " +
                        "container-width-reporting or 32-bit-capable alt, 24-bit source; WL-FC1b; " +
                        "Seam 1: payloadFormat S32_LE→S24_IN_32)")
                    candidate.copy(payloadFormat = PayloadFormat.S24_IN_32)
                } else if (isContainerExpansionPermissiveCaseA) {
                    log.add("BIT_PERFECT: CONTAINER_EXPANSION_PERMISSIVE — " +
                        "Alt ${candidate.profile.alternateSetting} admitted (24-in-32 MSB-justified, " +
                        "S24_IN_32 payload, UAC2 §2.3.1.7.1; Rite of the Faithful Container WL-FC1)")
                    candidate
                } else if (isContainerExpansionPermissiveCaseC) {
                    // Case C: synthesise corrected candidate — payloadFormat rewritten S24_3LE→S16_IN_S24_3LE.
                    // The candidate's profile (descriptor truth, profile.bitResolution=24) is preserved.
                    // bitResolution override is Seam 2. WL-FC2.
                    log.add("BIT_PERFECT: CONTAINER_EXPANSION_PERMISSIVE — " +
                        "Alt ${candidate.profile.alternateSetting} admitted (16-in-24 MSB-justified, " +
                        "3-byte subslot, 16-bit source; WL-FC2 Case C; " +
                        "Seam 1: payloadFormat S24_3LE→S16_IN_S24_3LE)")
                    candidate.copy(payloadFormat = PayloadFormat.S16_IN_S24_3LE)
                } else if (isContainerExpansionPermissiveCaseD) {
                    // Case D: synthesise corrected candidate — payloadFormat rewritten →S16_IN_4BYTE_SUBSLOT
                    // regardless of descriptor bitResolution (24 or 32); wire bytes are identical.
                    // The candidate's profile (descriptor truth) is preserved.
                    // bitResolution override is Seam 2. WL-FC2.
                    log.add("BIT_PERFECT: CONTAINER_EXPANSION_PERMISSIVE — " +
                        "Alt ${candidate.profile.alternateSetting} admitted (16-in-4-byte-subslot MSB-justified, " +
                        "4-byte subslot, 16-bit source, descriptorBitRes=${candidate.profile.bitResolution}; " +
                        "WL-FC2 Case D; Seam 1: payloadFormat→S16_IN_4BYTE_SUBSLOT)")
                    candidate.copy(payloadFormat = PayloadFormat.S16_IN_4BYTE_SUBSLOT)
                } else {
                    candidate
                }
            }
            if (eligible.isEmpty()) {
                log.add("BIT_PERFECT: all candidates eliminated — no regime can deliver source exactly")
                return RegimeSelection.Rejected(
                    reason = TrackRejectionReason.NO_EXACT_REGIME,
                    policy = policy,
                    candidateCount = profiles.size,
                    selectionLog = log,
                )
            }
            eligible
        } else {
            admissionResult.admitted
        }

        // Applied IMMEDIATELY BEFORE RegimeRanker.rank so the Wide target's depth constrains which alt the
        // ranker ever sees. The Wide rate is resolved upstream ([resolveWideOutputPair], then admission); the
        // depth filter is here. A synthetic PCM source from DSD consumes Wide's depth like any PCM source.
        // Inert (null depth) under every other policy and for a Wide Auto depth. If no admitted alt carries
        // the depth, the empty list refuses honestly (charter VI.1).
        val depthFilteredCandidates = filterCandidatesByWideDepth(
            candidates = rankingCandidates,
            wideDepthBits = effectiveDepthBits,
        )

        if (depthFilteredCandidates.isEmpty() && rankingCandidates.isNotEmpty()) {
            // Non-empty before filter -> the Wide depth eliminated all candidates.
            // Honest refusal: name the output-target conflict explicitly (charter VI.1).
            log.add("Wide depth pre-filter: all ${rankingCandidates.size} candidate(s) eliminated — " +
                "no alt carries bitResolution=$effectiveDepthBits (output constraint conflict)")
            return RegimeSelection.Rejected(
                reason = TrackRejectionReason.WIDE_OUTPUT_TARGET_CONFLICT,
                policy = policy,
                candidateCount = candidateProfiles.size,
                selectionLog = log,
            )
        }

        if (depthFilteredCandidates.size < rankingCandidates.size) {
            log.add("Wide depth pre-filter: narrowed ${rankingCandidates.size} → " +
                "${depthFilteredCandidates.size} candidate(s) (bitResolution=$effectiveDepthBits)")
        }

        log.add("Ranking: policy=$policy")

        val rankResult = RegimeRanker.rank(
            candidates = depthFilteredCandidates,
            policy = policy,
            sourceFormat = sourceFormat,
            quirkProfile = quirkProfile,
            requestedSampleRateHz = requestedSampleRateHz,
        )

        // Defensive: null from BIT_PERFECT without source, or empty candidate edge case
        if (rankResult == null) {
            val reason = if (policy == FidelityPolicy.BIT_PERFECT) {
                TrackRejectionReason.NO_EXACT_REGIME
            } else {
                TrackRejectionReason.NO_PROFILES_AVAILABLE
            }
            return RegimeSelection.Rejected(
                reason = reason,
                policy = policy,
                candidateCount = profiles.size,
                selectionLog = log,
            )
        }

        // Log ranked order — sort mirrors RegimeRanker.rankBitPerfect: subslotSize ascending,
        // then alternateSetting ascending, then interfaceNumber ascending, so Ranking: #1 always
        // matches the actual winner.
        // Uses depthFilteredCandidates (the actual set passed to rank) — not rankingCandidates.
        val ranked = depthFilteredCandidates.sortedWith(
            compareBy<TransportRegimeCandidate> { it.profile.subslotSize }
                .thenBy { it.profile.alternateSetting }
                .thenBy { it.profile.interfaceNumber }
        )
        ranked.forEachIndexed { index, candidate ->
            val p = candidate.profile
            log.add("Ranking: #${index + 1} Alt${p.alternateSetting}(iface${p.interfaceNumber})/${candidate.payloadFormat}/sub${p.subslotSize}/bit${p.bitResolution}")
        }
        log.add("Ranking: Winner Alt${rankResult.winner.profile.alternateSetting}(iface${rankResult.winner.profile.interfaceNumber}) by ${rankResult.principle}")

        val winner = rankResult.winner

        // WL-FC1b override — Seam 2 (construction-site bit-resolution override).
        //
        // Case B candidates (container-width-reporting DAC or 32-bit-capable alt with a 24-bit
        // source) enter the ranker with profile.bitResolution=32 and payloadFormat=S24_IN_32
        // (the latter already corrected at Seam 1 above). Here we derive the EFFECTIVE bit
        // resolution: 24 for Case B, profile.bitResolution for all other cases. This override
        // is applied to BOTH TransportRegime.bitResolution AND StreamSpec.bitResolution so that
        // downstream consumers (SessionCreationDispatcher eligibility check, SessionFactory
        // float-path packer selection, DVC gainShiftBits) all see the correct effective depth.
        //
        // GATE — isCaseB requires ALL FIVE clauses:
        //   (1) sourceFormat != null
        //   (2) sourceBitDepth == 24
        //   (3) profile.bitResolution == 32
        //   (4) profile.subslotSize == 4
        //   (5) winner.payloadFormat == S24_IN_32
        //
        // Clause (5) is the load-bearing policy guard introduced by WL-FC1b-FIX1.
        // Seam 1 (the candidate-level payloadFormat rewrite S32_LE → S24_IN_32) lives inside
        // the BIT_PERFECT-only block of `classify` and never fires under non-BP policies (Wide,
        // EXACT_SOURCE_MATCH). Under Wide or ESM, a Case-B-shape descriptor (bitResolution=32,
        // subslotSize=4) with a 24-bit source produces a candidate whose payloadFormat stays at
        // the admission-inferred S32_LE — Seam 1 never executed. Clause (5) checks the
        // winner's actual payloadFormat and therefore serves as a proxy for "did Seam 1 fire?".
        //
        // Invariant: isCaseB ↔ winner.payloadFormat == S24_IN_32.
        // This invariant is the structural consistency guard that prevents a
        // (payloadFormat=S32_LE, bitResolution=24) StreamSpec from ever being constructed —
        // the combination that caused PcmPacker.computeOutputSize (the S32_LE `require`) to throw E07 under Wide policy
        // ("S32_LE requires resolution 32, got 24") before WL-FC1b-FIX1.
        //
        // Under non-BP policies, the Case-B-shape descriptor retains its native
        // S32_LE payloadFormat and bitResolution=32 representation. No override fires.
        // Wide and EXACT_SOURCE_MATCH traverse the float pipeline with the descriptor's
        // native format; the permissive admission fallback chain (WL-FC1 / WL-FC1b) is
        // a BIT_PERFECT-only concern.
        //
        // PRESERVED: TransportRegime.descriptorBitDepth = winner.profile.bitResolution
        //   For Case B this retains the descriptor's literal value (32), satisfying diag.Dev1
        //   (diagnostic surface honesty).
        //
        // PRESERVED: winner.profile (DescriptorProfile) is NEVER mutated — scanner truth is
        //   immutable. The isCaseB predicate is recomputed here from winner.profile and
        //   winner.payloadFormat rather than carried through the candidate because
        //   TransportRegimeCandidate's data model has no effective-bit-depth field.
        //
        // NOTE: payloadFormat is read from winner.payloadFormat (already S24_IN_32 from Seam 1
        //   for Case B under BIT_PERFECT, or the original inferred value for all other cases).
        //   No re-inference is needed here.
        val isCaseB = sourceFormat != null &&
            sourceFormat.sourceBitDepth == 24 &&
            winner.profile.bitResolution == 32 &&
            winner.profile.subslotSize == 4 &&
            winner.payloadFormat == PayloadFormat.S24_IN_32

        // WL-FC2 — Seam 2 guard for Cases C and D (six-clause symmetric form).
        // The `winner.payloadFormat == S16_IN_*` clause remains the load-bearing structural gate:
        // Seam 1 only emits those tokens under `policy == BIT_PERFECT`, so this clause alone
        // guarantees the override fires only post-Seam-1. The five additional clauses
        // (policy, sourceFormat, sourceBitDepth, subslotSize, bitResolution) are local-discipline
        // duplicates of Seam 1's admission scope (the BIT_PERFECT `eligible` mapping above) — they
        // make the predicate's intent readable at a single grep, matching the clause-per-line shape
        // of `isCaseB` above.
        // isCaseD's bitResolution clause is a disjunction (24 OR 32), mirroring Seam 1 Case D
        // which admits both descriptor-truth bitResolutions for 16-in-4byte-subslot transport.
        val isCaseC = policy == FidelityPolicy.BIT_PERFECT &&
            sourceFormat != null &&
            sourceFormat.sourceBitDepth == 16 &&
            winner.profile.subslotSize == 3 &&
            winner.profile.bitResolution == 24 &&
            winner.payloadFormat == PayloadFormat.S16_IN_S24_3LE

        val isCaseD = policy == FidelityPolicy.BIT_PERFECT &&
            sourceFormat != null &&
            sourceFormat.sourceBitDepth == 16 &&
            winner.profile.subslotSize == 4 &&
            winner.profile.bitResolution in setOf(24, 32) &&
            winner.payloadFormat == PayloadFormat.S16_IN_4BYTE_SUBSLOT

        val effectiveBitResolution = when {
            isCaseB -> 24
            isCaseC -> 16
            isCaseD -> 16
            else -> winner.profile.bitResolution
        }

        // Determine the realized AdmissionCase for this winner.
        // TIGHT_PACK: no Seam-1/Seam-2 override fired — source depth matches descriptor exactly.
        // CASE_A: Case A (WL-FC1): sourceBitDepth==24, bitResolution==24, subslotSize==4,
        //         payloadFormat was already S24_IN_32 from admission inference; no Seam 1 rewrite.
        // CASE_B: WL-FC1b winner; Seam 1 rewrote S32_LE→S24_IN_32, Seam 2 overrides bitRes 32→24.
        // CASE_C: WL-FC2 winner; Seam 1 rewrote S24_3LE→S16_IN_S24_3LE, Seam 2 overrides bitRes→16.
        // CASE_D: WL-FC2 winner; Seam 1 rewrote →S16_IN_4BYTE_SUBSLOT, Seam 2 overrides bitRes→16.
        // NATIVE: all other PCM regimes (WIDE/SOURCE_MATCHING native, tight-pack that didn't match).
        //
        // Case A detection: sourceFormat!=null, sourceBitDepth==24, bitResolution==24,
        // subslotSize==4, payloadFormat==S24_IN_32. The admission filter infers S24_IN_32 for
        // spec-compliant 24-in-32 alts; Seam 1 does NOT rewrite because the payloadFormat is
        // already correct. isCaseB is false (bitResolution==24, not 32) so we check independently.
        //
        // isCaseA and isTightPack are gated on BIT_PERFECT policy.
        // Under WIDE/SOURCE_MATCHING, a descriptor matching Case A shape (bitRes=24, subslot=4,
        // S24_IN_32) or tight-pack shape (sourceBitDepth == bitResolution) must render NATIVE —
        // the case labels ([BP A], [TP]) are BP-only doctrinal designations.
        // isCaseB/C/D are implicitly policy-gated via their payloadFormat clause (Seam 1 is
        // BP-only); isCaseA and isTightPack have no such structural gate — this explicit check
        // closes the gap.
        val isCaseA = policy == FidelityPolicy.BIT_PERFECT &&
            !isCaseB && !isCaseC && !isCaseD &&
            sourceFormat != null &&
            sourceFormat.sourceBitDepth == 24 &&
            winner.profile.bitResolution == 24 &&
            winner.profile.subslotSize == 4 &&
            winner.payloadFormat == PayloadFormat.S24_IN_32
        val isTightPack = policy == FidelityPolicy.BIT_PERFECT &&
            !isCaseA && !isCaseB && !isCaseC && !isCaseD &&
            sourceFormat != null &&
            sourceFormat.sourceBitDepth == winner.profile.bitResolution &&
            winner.profile.subslotSize == winner.profile.bitResolution / 8

        val realizedCase: AdmissionCase = when {
            isCaseA -> AdmissionCase.CASE_A
            isCaseB -> AdmissionCase.CASE_B
            isCaseC -> AdmissionCase.CASE_C
            isCaseD -> AdmissionCase.CASE_D
            isTightPack -> AdmissionCase.TIGHT_PACK
            else -> AdmissionCase.NATIVE
        }

        if (isCaseB) {
            // Seam 2 effect: bitResolution overridden from descriptor 32 → effective 24.
            // descriptorBitDepth preserved at winner.profile.bitResolution (32) for diag.Dev1
            // compliance. WL-FC1b.
            log.add("WL-FC1b Seam 2: Alt${winner.profile.alternateSetting} " +
                "bitResolution override descriptorBitDepth=32→effective=24; " +
                "payloadFormat=${winner.payloadFormat} (from Seam 1)")
        }
        if (isCaseC) {
            // Seam 2 effect: bitResolution overridden from descriptor 24 → effective 16.
            // descriptorBitDepth preserved at winner.profile.bitResolution (24) for diag.Dev1
            // compliance. WL-FC2 Case C.
            log.add("WL-FC2 Case C Seam 2: Alt${winner.profile.alternateSetting} " +
                "bitResolution override descriptorBitDepth=24→effective=16; " +
                "payloadFormat=${winner.payloadFormat} (from Seam 1)")
        }
        if (isCaseD) {
            // Seam 2 effect: bitResolution overridden from descriptor ${winner.profile.bitResolution} → effective 16.
            // descriptorBitDepth preserved at winner.profile.bitResolution for diag.Dev1
            // compliance. WL-FC2 Case D.
            log.add("WL-FC2 Case D Seam 2: Alt${winner.profile.alternateSetting} " +
                "bitResolution override descriptorBitDepth=${winner.profile.bitResolution}→effective=16; " +
                "payloadFormat=${winner.payloadFormat} (from Seam 1)")
        }

        val regime = TransportRegime(
            alternateSetting = winner.profile.alternateSetting,
            sampleRateHz = requestedSampleRateHz,
            channelCount = effectiveChannelCount,
            bitResolution = effectiveBitResolution,
            subslotSize = winner.profile.subslotSize,
            payloadFormat = winner.payloadFormat,
            descriptorBitDepth = winner.profile.bitResolution, // descriptor truth preserved (32 for Case B, 24/32 for Case D)
            realizedCase = realizedCase,
        )

        val streamSpec = StreamSpec(
            alternateSetting = winner.profile.alternateSetting,
            sampleRateHz = requestedSampleRateHz,
            channelCount = effectiveChannelCount,
            subslotSize = winner.profile.subslotSize,
            bitResolution = effectiveBitResolution,
            payloadFormat = winner.payloadFormat,
            endpointAddress = winner.profile.endpointAddress,
            feedbackEndpointAddress = winner.profile.feedbackEndpointAddress,
            feedbackMaxPacketSize = winner.profile.feedbackMaxPacketSize,
            feedbackEndpointInterval = winner.profile.feedbackEndpointInterval,
            usbSpeedClass = winner.profile.usbSpeedClass,
            syncType = winner.profile.syncType,
            maxPacketSize = winner.profile.maxPacketSize,
        )

        return RegimeSelection.Selected(
            regime = regime,
            streamSpec = streamSpec,
            policy = policy,
            wideOutputTargetSnapshot = wideOutputTarget.takeIf { isWide(userPolicy) },
            principle = rankResult.principle,
            candidateCount = profiles.size,
            admittedCount = admissionResult.admitted.size,
            excludedCount = admissionResult.excluded,
            selectionLog = log,
        )
    }

    /**
     * True when a source of [channelCount] channels can be mixed down to stereo by
     * `MultichannelToStereoPcmSource`: its layout - the [declaredLayout] only when it agrees with the count,
     * else the count's inference - is a downmix-supported layout (3.0 and 5.1). A declared layout whose
     * channel count disagrees with [channelCount] is ignored, never trusted over the count. The predicate behind
     * both "no stereo mixdown" refusals: the Modulated arm ([TrackRejectionReason.MODULATED_DSD_UNDELIVERABLE]) and
     * Wide ([TrackRejectionReason.WIDE_NO_STEREO_MIXDOWN]) each keep their own reason. Callers test mono and
     * stereo themselves; those need no mixdown.
     */
    internal fun hasStereoMixdown(channelCount: Int, declaredLayout: ChannelLayout?): Boolean {
        val layout: ChannelLayout = declaredLayout?.takeIf { it.channelCount == channelCount }
            ?: ChannelLayout.inferFromChannelCount(channelCount)
            ?: return false
        return DownmixSupport.isDownmixSupported(layout)
    }

    /**
     * `MODULATED_DSD` PCM arm - the creed's real admission.
     *
     * The creed modulates a PCM source to native DSD in the float domain, so it never ranks a PCM
     * alternate: the DAC's NATIVE DSD alternate at the target rate is the only candidate, and
     * the track is admitted only if the modulator can reach that rate from the source's. Each
     * refusal is typed and names its own cause (charter B2, VI.1 - never a silent degradation):
     *  - [TrackRejectionReason.MODULATED_DSD_UNDELIVERABLE]: multichannel the Engine cannot downmix
     *    to stereo (the unit models one or two channels) or a missing source format (caller
     *    defects, refused rather than guessed);
     *  - [TrackRejectionReason.MODULATED_DSD_NO_NATIVE_ALT]: the DAC has no native DSD alternate at
     *    the target rate, or no target rate applies because the stored rate lies below the DAC's
     *    lowest (the derivation never raises it);
     *  - [TrackRejectionReason.MODULATED_DSD_SOURCE_RATE_FAMILY]: the source rate is outside the two
     *    families the unit converts (44.1 kHz x 2^i, 48 kHz x 2^i);
     *  - [TrackRejectionReason.MODULATED_DSD_OVERSAMPLING_FLOOR]: the target is below the unit's
     *    minimum oversampling ratio for this source rate.
     *
     * The unit's verdict is read through [DsdModulatorSupport], the pure-Kotlin mirror of the
     * native `Supports()` (pinned against it by census and an instrumented grid sweep): this
     * classifier is JVM-testable and never loads the native library.
     *
     * The wire is STEREO always: a mono source is fanned out and a 3.0 / 5.1 source is downmixed
     * BEFORE the unit (at session build), so the regime's channel count is 2. The regime carries
     * [TransportSourceKind.MODULATED_PCM] so a DSD-file <-> modulated-PCM boundary is a
     * REGIME_BREAK (cold start), never a drain-swap into a session whose truth would be wrong.
     */
    private fun classifyModulatedPcm(
        sourceFormat: SourceFormat?,
        profiles: List<DescriptorProfile>,
        policy: FidelityPolicy,
        dacDsdProfile: DsdCapabilityScanner.DacDsdProfile?,
        modulatedTargetRate: DsdRate?,
        log: MutableList<String>,
    ): RegimeSelection {
        fun refuse(reason: TrackRejectionReason, why: String): RegimeSelection {
            log.add("MODULATED_DSD: PCM source refused ($reason): $why")
            return RegimeSelection.Rejected(
                reason = reason,
                policy = policy,
                candidateCount = profiles.size,
                selectionLog = log,
            )
        }

        if (sourceFormat == null) {
            return refuse(TrackRejectionReason.MODULATED_DSD_UNDELIVERABLE, "no source format to classify")
        }
        // A null target is the derivation's verdict (`effectiveModulatedRate`): the DAC carries no
        // modulator rate at or below the listener's stored choice (or none is attached) - the clamp
        // never rises, so the track is refused typed against the DAC, naming no rate it lacks.
        val target = modulatedTargetRate
            ?: return refuse(
                TrackRejectionReason.MODULATED_DSD_NO_NATIVE_ALT,
                if (modulatedCreedRefusedOnlyForUnreadRates(dacDsdProfile)) {
                    "the DAC's sample rates could not be read, so the Engine offers no native DSD rate"
                } else {
                    "the DAC has no native DSD alternate at or below the stored target rate"
                },
            )

        // Channels: the unit models mono or stereo; more is downmixed first (3.0 and 5.1 only).
        val sourceChannels = sourceFormat.channelCount
        if (sourceChannels < 1) {
            return refuse(TrackRejectionReason.MODULATED_DSD_UNDELIVERABLE, "source declares $sourceChannels channels")
        }
        if (sourceChannels > DsdModulatorSupport.MAX_CHANNELS) {
            if (!hasStereoMixdown(sourceChannels, sourceFormat.channelLayout)) {
                return refuse(
                    TrackRejectionReason.MODULATED_DSD_UNDELIVERABLE,
                    "$sourceChannels channels have no stereo downmix",
                )
            }
        }

        // The DAC and the unit: the ONE admissibility predicate ([modulatedRateRefusal]) - only a native
        // DSD alternate at the target rate can carry the creed, and the unit must reach the target from
        // this source rate (stereo on the wire). The same predicate bounds the step-down and the cap.
        when (modulatedRateRefusal(dacDsdProfile, sourceFormat.sampleRateHz, target)) {
            null -> Unit
            TrackRejectionReason.MODULATED_DSD_NO_NATIVE_ALT -> return refuse(
                TrackRejectionReason.MODULATED_DSD_NO_NATIVE_ALT,
                if (modulatedCreedRefusedOnlyForUnreadRates(dacDsdProfile)) {
                    "the DAC's sample rates could not be read, so the Engine does not offer ${target.displayName}"
                } else {
                    "the DAC has no native DSD alternate at ${target.displayName}"
                },
            )
            TrackRejectionReason.MODULATED_DSD_SOURCE_RATE_FAMILY -> return refuse(
                TrackRejectionReason.MODULATED_DSD_SOURCE_RATE_FAMILY,
                "${sourceFormat.sampleRateHz} Hz is outside the 44.1 kHz and 48 kHz families",
            )
            TrackRejectionReason.MODULATED_DSD_OVERSAMPLING_FLOOR -> return refuse(
                TrackRejectionReason.MODULATED_DSD_OVERSAMPLING_FLOOR,
                "${target.displayName} is below the minimum oversampling ratio for ${sourceFormat.sampleRateHz} Hz",
            )
            else -> return refuse(
                TrackRejectionReason.MODULATED_DSD_UNDELIVERABLE,
                "the modulator does not carry ${target.displayName} at $WIRE_CHANNELS channels",
            )
        }
        // Admitted: the predicate guarantees the witnessed native alternate exists.
        val nativeProfile = checkNotNull(dacDsdProfile?.creedNativeProfile(target)) {
            "modulatedRateRefusal admitted ${target.displayName} without a native profile"
        }

        val built = buildNativeDsdRegime(
            nativeProfile = nativeProfile,
            dsdRate = target,
            channelCount = WIRE_CHANNELS,
            sourceKind = TransportSourceKind.MODULATED_PCM,
        )
        log.add(
            "MODULATED_DSD: PCM ${sourceFormat.sampleRateHz}Hz/${sourceChannels}ch -> ${target.displayName} via " +
                "Alt${nativeProfile.alternateSetting} at ${built.regime.sampleRateHz}Hz packed (${nativeProfile.subslotSize}-byte)"
        )
        return RegimeSelection.Selected(
            regime = built.regime,
            streamSpec = built.streamSpec,
            policy = policy,
            principle = RegimeSelectionPrinciple.DSD_ROUTED,
            candidateCount = profiles.size,
            admittedCount = 1,
            excludedCount = profiles.size - 1,
            selectionLog = log,
        )
    }

    /** The wire channel count of a modulated session: stereo always (mono is fanned out, 3.0 / 5.1 downmixed, before the unit). */
    private const val WIRE_CHANNELS = MODULATED_WIRE_CHANNELS

    /** A native-DSD regime and its stream spec, built together so the two cannot disagree. */
    private data class NativeDsdRegime(val regime: TransportRegime, val streamSpec: StreamSpec)

    /**
     * The ONE construction of a native-DSD regime + spec from a DAC's native alternate: shared by
     * the DSD-FILE arm ([classifyDsd], [TransportSourceKind.FILE_BYTES]) and the modulated-PCM arm
     * ([classifyModulatedPcm], [TransportSourceKind.MODULATED_PCM]), so the two cannot drift: the
     * wire is the same native stream and only the provenance differs.
     */
    private fun buildNativeDsdRegime(
        nativeProfile: DescriptorProfile,
        dsdRate: DsdRate,
        channelCount: Int,
        sourceKind: TransportSourceKind,
    ): NativeDsdRegime {
        // Packed rate: DSD byte rate / subslotSize.
        // DSD byte rate = bitRateHz / 8. Each "sample" packs subslotSize DSD bytes.
        val packedRateHz = DsdCapabilityScanner.packedRateHz(dsdRate, nativeProfile.subslotSize)
        val regime = TransportRegime(
            alternateSetting = nativeProfile.alternateSetting,
            sampleRateHz = packedRateHz,
            channelCount = channelCount,
            bitResolution = nativeProfile.bitResolution,
            subslotSize = nativeProfile.subslotSize,
            payloadFormat = PayloadFormat.DSD_RAW,
            descriptorBitDepth = nativeProfile.bitResolution,
            // DSD-RAW is class-crossing; no container-expansion predicate applies.
            // NATIVE is the doctrinally correct sentinel (AdmissionCase KDoc). WL-FC2.
            realizedCase = AdmissionCase.NATIVE,
            sourceKind = sourceKind,
        )
        val streamSpec = StreamSpec(
            alternateSetting = nativeProfile.alternateSetting,
            sampleRateHz = packedRateHz,
            channelCount = channelCount,
            subslotSize = nativeProfile.subslotSize,
            bitResolution = nativeProfile.bitResolution,
            payloadFormat = PayloadFormat.DSD_RAW,
            endpointAddress = nativeProfile.endpointAddress,
            feedbackEndpointAddress = nativeProfile.feedbackEndpointAddress,
            feedbackMaxPacketSize = nativeProfile.feedbackMaxPacketSize,
            feedbackEndpointInterval = nativeProfile.feedbackEndpointInterval,
            usbSpeedClass = nativeProfile.usbSpeedClass,
            syncType = nativeProfile.syncType,
            maxPacketSize = nativeProfile.maxPacketSize,
        )
        return NativeDsdRegime(regime, streamSpec)
    }

    /**
     * DSD-specific classification. Routes DSD sources via [DsdRegimeRouter] cascade.
     *
     * - **Native DSD**: Live. [DsdRegimeRouter.route] selects the DAC's native DSD alternate
     *   (from [DsdCapabilityScanner.DacDsdProfile.nativeDsdRates], which the scanner populates
     *   from the descriptors) and, if the file's packed rate x channels fits the endpoint's
     *   packet ([UsbIsoMath.packetGeometryFits]), [buildNativeDsdRegime] builds the regime and
     *   its stream spec; otherwise the file is refused typed
     *   ([TrackRejectionReason.PACKET_GEOMETRY_EXCEEDED]).
     * - **DoP**: Builds regime from the PCM alt at the DoP carrier rate.
     * - **PCM fallback**: Re-enters [classify] with a PCM [SourceFormat] at 44.1kHz.
     * - **Rejected**: Named reason ([TrackRejectionReason.NO_NATIVE_DSD] or similar).
     *
     * Wide-ness is `isWide(userPolicy)`, equal to `policy == WIDE` (see [classify]).
     */
    private fun classifyDsd(
        sourceFormat: SourceFormat,
        profiles: List<DescriptorProfile>,
        requestedChannelCount: Int,
        policy: FidelityPolicy,
        quirkProfile: DeviceQuirkProfile,
        dacDsdProfile: DsdCapabilityScanner.DacDsdProfile?,
        dsdOverride: DsdTransportOverride,
        wideOutputTarget: WideOutputTarget,
        userPolicy: FidelityPolicy,
        refusedRatesHz: Set<Int>,
        scanBaselineRateHz: Int?,
        log: MutableList<String>,
    ): RegimeSelection {
        val dsdMultiplier = sourceFormat.dsdRateMultiplier
        if (dsdMultiplier == null) {
            log.add("DSD: encoding=DSD but dsdRateMultiplier is null — rejected")
            return RegimeSelection.Rejected(
                reason = TrackRejectionReason.NO_EXACT_REGIME,
                policy = policy,
                candidateCount = profiles.size,
                selectionLog = log,
            )
        }

        val dsdBitRateHz = 44100L * dsdMultiplier
        val dsdRate = DsdRate.fromBitRateHz(dsdBitRateHz)
        if (dsdRate == null) {
            log.add("DSD: unrecognized rate ${dsdBitRateHz}Hz (multiplier=$dsdMultiplier) — rejected")
            return RegimeSelection.Rejected(
                reason = TrackRejectionReason.NO_EXACT_REGIME,
                policy = policy,
                candidateCount = profiles.size,
                selectionLog = log,
            )
        }

        val effectiveProfile = dacDsdProfile ?: DsdCapabilityScanner.DacDsdProfile()

        // Force*
        // overrides (Force DoP, Force DoP ceiling, Force PCM) are route preferences for SOURCE_MATCHING alone,
        // NOT heresies. Under BIT_PERFECT, the user has chosen strict gatekeeping — they want every track to
        // play strictly bit-perfect or not play at all. Route overrides have no place under a single-route policy.
        //
        // Therefore: under BIT_PERFECT (and every policy but SOURCE_MATCHING), the override is silently inactivated by
        // collapsing to Auto. The user receives a policy-mismatch warning in
        // the Artificer's Annex → DSD Transport subsection directing them
        // to switch to Source Matching if they want the override to take effect.
        // The stored preference is preserved unchanged.
        //
        // DVC remains the SOLE heresy under BIT_PERFECT because it can preserve
        // the BP-eligible path (integer bypass) while adding a post-reservoir
        // gain stage. Force* overrides cannot preserve any BP path — they
        // explicitly choose a non-Native route.
        // The MODULATED_DSD creed is likewise a single-route policy for a DSD file (native or
        // refused typed): every Force* override collapses to Auto under it, stored value
        // preserved (the same precedent, extended by name).
        // WIDE is a single-route policy too: every DSD source is decimated to the Wide pair,
        // so the override cannot act. Only SOURCE_MATCHING honours it ([honoursDsdTransportOverride]); the
        // effective value is derived by [effectiveDsdTransportOverride], the stored value is never written.
        val effectiveOverride = effectiveDsdTransportOverride(policy, dsdOverride)
        if (!policy.honoursDsdTransportOverride() && dsdOverride !is DsdTransportOverride.Auto) {
            log.add("DSD override $dsdOverride inactive under $policy — collapsing to Auto " +
                "(only Source Matching honours the override)")
        }

        log.add("DSD: ${dsdRate.displayName} source, policy=$policy, override=$effectiveOverride, " +
            "nativeRates=${effectiveProfile.nativeDsdRates.size}, " +
            "dopRates=${effectiveProfile.dopCapableRates.size}" +
            (if (effectiveProfile.withheldNativeRates.isEmpty()) "" else
                ", withheldNative=${effectiveProfile.withheldNativeRates.toSortedMap()}"))

        // The classifier is a pure structural function — it routes DSD without DSP knowledge.
        // DSP-aware float-domain gating (digital volume, convolver) happens at session-build-time
        // via PlaybackEngine.maybeOverrideDsdSpecForDsp().
        // Law I.2: policy precedes runtime. DSP state is runtime.

        // Build the DSD route based on the (effective) override. The Auto branch
        // uses cascade exhaustion for PCM fallback (Native→DoP→PCM). The Force*
        // branches build the route directly with override-specific fallback
        // semantics — but only fire under non-BP policies because effectiveOverride
        // collapses Force* to Auto under BIT_PERFECT (see the doctrinal note above).
        val dsdRoute: DsdRouteResult = when (effectiveOverride) {
            is DsdTransportOverride.Auto -> {
                val rawRoute = DsdRegimeRouter.route(
                    dsdRate,
                    policy,
                    effectiveProfile,
                    effectiveOverride.preferDoP,
                    channelCount = requestedChannelCount,
                )
                // When Auto routing cascade-exhausts to
                // PCM fallback: decimate to the highest rate the DAC ADVERTISES
                // that satisfies the byte-step constraint.
                if (rawRoute is DsdRouteResult.PcmFallback && isWide(userPolicy)) {
                    // Wide: the router named the route; the rate is the Wide pair's, resolved at the PcmFallback arm
                    // below. The DAC's advertised-rate gate does not apply (DSD_NO_FALLBACK_RATE is replaced by the
                    // pair; with no pair the track is refused WIDE_NO_PCM_OUTPUT there).
                    rawRoute
                } else if (rawRoute is DsdRouteResult.PcmFallback) {
                    val fallbackRateHz = when (val fallback = dsdPcmFallbackRate(
                        userPolicy, dsdRate, profiles, wideOutputTarget, refusedRatesHz, scanBaselineRateHz,
                    )) {
                        is DsdPcmFallbackRate.Rate -> fallback.rateHz
                        is DsdPcmFallbackRate.Refused -> {
                            log.add("DSD: no Native/DoP available and no advertised byte-aligned PCM rate")
                            return RegimeSelection.Rejected(
                                reason = fallback.reason,
                                policy = policy,
                                candidateCount = profiles.size,
                                selectionLog = log,
                            )
                        }
                    }
                    log.add("DSD: no Native/DoP available — PCM fallback at ${fallbackRateHz}Hz " +
                            "(was ${rawRoute.targetRateHz}Hz from cascade default)")
                    DsdRouteResult.PcmFallback(dsdRate, fallbackRateHz)
                } else {
                    rawRoute
                }
            }

            DsdTransportOverride.ForceDoP -> {
                // Hard DoP: skip Native entirely. Try DoP for the source rate;
                // fall through to PCM at DAC max (selectPcmFallbackRateHz) if
                // DoP is unavailable for this rate.
                val dopProfile = effectiveProfile.dopProfiles[dsdRate]
                val dopAvailable = dsdRate in effectiveProfile.dopCapableRates && dopProfile != null
                if (dopAvailable) {
                    val carrierRate = com.voxmachinaaudio.player.audio.dsd.DopPacker
                        .carrierRateHz(dsdRate.bitRateHz)
                    log.add("DSD: ForceDoP → DoP via Alt${dopProfile!!.alternateSetting} at ${carrierRate}Hz carrier")
                    DsdRouteResult.DoP(dsdRate, dopProfile, carrierRate)
                } else {
                    val fallbackRateHz = when (val fallback = dsdPcmFallbackRate(
                        userPolicy, dsdRate, profiles, wideOutputTarget, refusedRatesHz, scanBaselineRateHz,
                    )) {
                        is DsdPcmFallbackRate.Rate -> fallback.rateHz
                        is DsdPcmFallbackRate.Refused -> {
                            log.add("DSD: ForceDoP → no admissible PCM rate available")
                            return RegimeSelection.Rejected(
                                reason = fallback.reason,
                                policy = policy,
                                candidateCount = profiles.size,
                                selectionLog = log,
                            )
                        }
                    }
                    log.add("DSD: ForceDoP → PCM fallback at ${fallbackRateHz}Hz (no DoP path for ${dsdRate.displayName})")
                    DsdRouteResult.PcmFallback(dsdRate, fallbackRateHz)
                }
            }

            is DsdTransportOverride.ForceDoPCeiling -> {
                val ceiling = effectiveOverride.maxDsdRate
                val withinCeiling = dsdRate.bitRateHz <= ceiling.bitRateHz
                val dopProfile = effectiveProfile.dopProfiles[dsdRate]
                val dopAvailable = dsdRate in effectiveProfile.dopCapableRates && dopProfile != null
                if (withinCeiling && dopAvailable) {
                    val carrierRate = com.voxmachinaaudio.player.audio.dsd.DopPacker
                        .carrierRateHz(dsdRate.bitRateHz)
                    log.add("DSD: ForceDoPCeiling(${ceiling.displayName}) → DoP via Alt${dopProfile!!.alternateSetting} " +
                        "at ${carrierRate}Hz carrier (source ≤ ceiling)")
                    DsdRouteResult.DoP(dsdRate, dopProfile, carrierRate)
                } else {
                    // Source > ceiling OR DoP not available.
                    // Fallback rate is the CEILING's natural DoP carrier rate, NOT
                    // DAC max. This honors the user's stated CPU restraint — the
                    // whole point of choosing a ceiling is to bound processing per
                    // second. If the carrier rate isn't advertised by the DAC, fall
                    // through to the highest-admissible rate ≤ the carrier rate.
                    //
                    // Filter candidates by admission, not just by
                    // raw advertised rate union. Some descriptor sets advertise
                    // rates that fail admission (USB bandwidth, packet geometry,
                    // etc.); choosing one of those would yield a less clear late
                    // failure path instead of an immediate DSD_NO_FALLBACK_RATE.
                    val ceilingCarrierRate = com.voxmachinaaudio.player.audio.dsd.DopPacker
                        .carrierRateHz(ceiling.bitRateHz)
                    // Reachability vocabulary: discrete rates PLUS continuous-range bounds
                    // (continuous-range completeness: USB Audio Data Formats 1.0 §2.2.5, Table 2-2,
                    // a different document from USB Audio 1.0). A continuous endpoint can serve
                    // any rate in [lower, upper]; include the bounds as candidates and clamp
                    // the carrier ceiling itself if it falls within a range.
                    val advertisedRates = profiles.flatMapTo(HashSet()) { it.sampleRates }
                    profiles.forEach { p ->
                        p.continuousRange?.let { range ->
                            advertisedRates.add(range.first)
                            advertisedRates.add(range.last)
                            // The carrier ceiling itself is admissible if in-range.
                            if (ceilingCarrierRate in range) advertisedRates.add(ceilingCarrierRate)
                        }
                    }
                    val candidates = advertisedRates
                        .filter { it <= ceilingCarrierRate }
                        .sortedDescending()
                    val effectiveRate = candidates.firstOrNull { rate ->
                        RegimeAdmissionFilter.admit(
                            profiles = profiles,
                            requestedSampleRateHz = rate,
                            requestedChannelCount = requestedChannelCount,
                            quirkProfile = quirkProfile,
                        ).admitted.isNotEmpty()
                    }
                    if (effectiveRate == null) {
                        log.add("DSD: ForceDoPCeiling(${ceiling.displayName}) — " +
                            "no admissible rate ≤ ${ceilingCarrierRate}Hz")
                        return RegimeSelection.Rejected(
                            reason = TrackRejectionReason.DSD_NO_FALLBACK_RATE,
                            policy = policy,
                            candidateCount = profiles.size,
                            selectionLog = log,
                        )
                    }
                    val reasonText = when {
                        !withinCeiling -> "source > ceiling"
                        else -> "no DoP path for ${dsdRate.displayName}"
                    }
                    log.add("DSD: ForceDoPCeiling(${ceiling.displayName}) → PCM fallback at " +
                        "${effectiveRate}Hz ($reasonText, ceiling carrier=${ceilingCarrierRate}Hz)")
                    DsdRouteResult.PcmFallback(dsdRate, effectiveRate)
                }
            }

            is DsdTransportOverride.ForcePcm -> {
                // Hard PCM: always decimate to the user's configured rate. Trust
                // the UI's speculative admission probe to have pre-filtered to
                // admissible rates; if the rate is somehow not admissible, the
                // regular admission stage will surface the failure with the
                // capability mismatch warning.
                log.add("DSD: ForcePcm → PCM at ${effectiveOverride.outputRateHz}Hz (user-configured)")
                DsdRouteResult.PcmFallback(dsdRate, effectiveOverride.outputRateHz)
            }
        }

        return when (dsdRoute) {
            is DsdRouteResult.Native -> {
                val nativeProfile = dsdRoute.profile
                // Packet geometry (the admission filter's Stage 6, the same predicate): the widest packet this
                // file's packed rate x channels needs must fit the alternate's endpoint. Otherwise the transport
                // would clamp every packet (each carries fewer frames than the rate needs, so the stream plays
                // short of its rate; only the clamp counter shows it); refuse it typed.
                val packedRateHz = DsdCapabilityScanner.packedRateHz(dsdRate, nativeProfile.subslotSize)
                if (!UsbIsoMath.packetGeometryFits(nativeProfile, packedRateHz, requestedChannelCount)) {
                    log.add("DSD: Native via Alt${nativeProfile.alternateSetting} refused - ${packedRateHz}Hz x " +
                        "${requestedChannelCount}ch exceeds the endpoint's ${nativeProfile.maxPacketSize}-byte packet")
                    return RegimeSelection.Rejected(
                        reason = TrackRejectionReason.PACKET_GEOMETRY_EXCEEDED,
                        policy = policy,
                        candidateCount = profiles.size,
                        selectionLog = log,
                    )
                }
                val built = buildNativeDsdRegime(
                    nativeProfile = nativeProfile,
                    dsdRate = dsdRate,
                    channelCount = requestedChannelCount,
                    sourceKind = TransportSourceKind.FILE_BYTES,
                )
                log.add("DSD: Native via Alt${nativeProfile.alternateSetting} at ${built.regime.sampleRateHz}Hz " +
                    "(${nativeProfile.subslotSize}-byte packed)")

                RegimeSelection.Selected(
                    regime = built.regime,
                    streamSpec = built.streamSpec,
                    policy = policy,
                    wideOutputTargetSnapshot = wideOutputTarget.takeIf { isWide(userPolicy) },
                    principle = RegimeSelectionPrinciple.DSD_ROUTED,
                    candidateCount = profiles.size,
                    admittedCount = 1,
                    excludedCount = profiles.size - 1,
                    selectionLog = log,
                )
            }

            is DsdRouteResult.DoP -> {
                val dopProfile = dsdRoute.profile
                val carrierRate = dsdRoute.carrierRateHz
                log.add("DSD: DoP via Alt${dopProfile.alternateSetting} at ${carrierRate}Hz carrier")

                val regime = TransportRegime(
                    alternateSetting = dopProfile.alternateSetting,
                    sampleRateHz = carrierRate,
                    channelCount = requestedChannelCount,
                    bitResolution = dopProfile.bitResolution,
                    subslotSize = dopProfile.subslotSize,
                    payloadFormat = PayloadFormat.DOP_24,
                    descriptorBitDepth = dopProfile.bitResolution,
                    // DoP is class-crossing (DSD bits in PCM frames); the container-expansion
                    // family scopes to PCM-source/PCM-wire only. No container-expansion predicate
                    // applies. NATIVE is the doctrinally correct sentinel per AdmissionCase KDoc and the WL-FC1 lineage clause. WL-FC2.
                    realizedCase = AdmissionCase.NATIVE,
                )

                val streamSpec = StreamSpec(
                    alternateSetting = dopProfile.alternateSetting,
                    sampleRateHz = carrierRate,
                    channelCount = requestedChannelCount,
                    subslotSize = dopProfile.subslotSize,
                    bitResolution = dopProfile.bitResolution,
                    payloadFormat = PayloadFormat.DOP_24,
                    endpointAddress = dopProfile.endpointAddress,
                    feedbackEndpointAddress = dopProfile.feedbackEndpointAddress,
                    feedbackMaxPacketSize = dopProfile.feedbackMaxPacketSize,
                    feedbackEndpointInterval = dopProfile.feedbackEndpointInterval,
                    usbSpeedClass = dopProfile.usbSpeedClass,
                    syncType = dopProfile.syncType,
                    maxPacketSize = dopProfile.maxPacketSize,
                )

                RegimeSelection.Selected(
                    regime = regime,
                    streamSpec = streamSpec,
                    policy = policy,
                    wideOutputTargetSnapshot = wideOutputTarget.takeIf { isWide(userPolicy) },
                    principle = RegimeSelectionPrinciple.DSD_ROUTED,
                    candidateCount = profiles.size,
                    admittedCount = 1,
                    excludedCount = profiles.size - 1,
                    selectionLog = log,
                )
            }

            is DsdRouteResult.PcmFallback -> {
                val outputRateHz = if (isWide(userPolicy)) {
                    // Wide: DSD is conformed to the Wide pair like any source. With no scan
                    // baseline to name Auto from there is no pair: the track is refused typed, never silenced and never carried
                    // native or DoP. DSD is otherwise admitted exactly where PCM at the same pair is: the
                    // PCM re-entry below applies the one admission and witness filter (a DAC with no PCM alternate at
                    // all is mapped to the same refusal after it).
                    // The one rate rule is [dsdPcmFallbackRate], which the dispatcher's DSP-forced fallback asks too.
                    when (val fallback = dsdPcmFallbackRate(
                        userPolicy, dsdRate, profiles, wideOutputTarget, refusedRatesHz, scanBaselineRateHz,
                    )) {
                        is DsdPcmFallbackRate.Refused -> {
                            log.add("DSD: Wide has no scan baseline to name the pair from — rejected")
                            return RegimeSelection.Rejected(
                                reason = fallback.reason,
                                policy = policy,
                                candidateCount = profiles.size,
                                selectionLog = log,
                            )
                        }
                        is DsdPcmFallbackRate.Rate -> {
                            log.add("DSD: Wide pair — PCM decimation to ${fallback.rateHz}Hz (depth=${fallback.wideDepthBits ?: "Auto"})")
                            fallback.rateHz
                        }
                    }
                } else {
                    log.add("DSD: PCM decimation fallback to ${dsdRoute.targetRateHz}Hz (automatic path rate)")
                    dsdRoute.targetRateHz
                }
                // Re-enter classify() with PCM SourceFormat. The DSD→PCM decimator
                // produces standard float32 at the target rate — treated as any other
                // PCM source from this point forward.
                // SAFETY: pcmSource uses default encoding=PCM, so the DSD preamble
                // will NOT trigger on re-entry. dacDsdProfile=null prevents routing.
                // This guarantees no infinite recursion.
                val pcmSource = SourceFormat(
                    sampleRateHz = outputRateHz,
                    channelCount = requestedChannelCount,
                    sourceBitDepth = 24,
                )
                val pcmResult = classify(
                    profiles = profiles,
                    requestedSampleRateHz = outputRateHz,
                    requestedChannelCount = requestedChannelCount,
                    policy = policy,
                    quirkProfile = quirkProfile,
                    sourceFormat = pcmSource,
                    codecClass = com.voxmachinaaudio.player.common.CodecClass.UNCOMPRESSED,
                    dacDsdProfile = null,
                    wideOutputTarget = wideOutputTarget,
                    userPolicy = userPolicy,
                    refusedRatesHz = refusedRatesHz,
                    scanBaselineRateHz = scanBaselineRateHz,
                )
                // Prepend DSD routing context to the PCM selection log
                val mergedLog = log + pcmResult.selectionLog
                when (pcmResult) {
                    is RegimeSelection.Selected -> pcmResult.copy(selectionLog = mergedLog)
                    is RegimeSelection.Rejected -> pcmResult.copy(
                        // Under Wide a DAC with no PCM-format alternate at all ([dacOffersNoPcmOutput]) has no pair to conform
                        // DSD to. An EMPTY list keeps the PCM result's own reason (NO_PROFILES_AVAILABLE) - the DAC is
                        // unscanned, not PCM-less - as does the source-intrinsic no-mixdown refusal. Any other rejection keeps its own reason.
                        reason = if (isWide(userPolicy) &&
                            pcmResult.reason != TrackRejectionReason.WIDE_NO_STEREO_MIXDOWN &&
                            dacOffersNoPcmOutput(profiles))
                            TrackRejectionReason.WIDE_NO_PCM_OUTPUT else pcmResult.reason,
                        selectionLog = mergedLog,
                    )
                }
            }

            is DsdRouteResult.Rejected -> {
                log.add("DSD: rejected — ${dsdRoute.reason}")
                RegimeSelection.Rejected(
                    reason = dsdRoute.reason,
                    policy = policy,
                    candidateCount = profiles.size,
                    selectionLog = log,
                )
            }
        }
    }

    /**
     * Select the decimator's intermediate PCM rate
     * for a DSD source under the two-stage fallback path.
     *
     * Returns the highest byte-aligned 44.1 kHz-family rate the byte-stepped
     * decimator (`dsd_decimator.cpp`) can produce for the given DSD source.
     * The "byte-aligned" constraint is `ratio >= 8 AND ratio % 8 == 0` where
     * `ratio = dsdRate.bitRateHz / rate`. Unlike [selectPcmFallbackRateHz],
     * this function does NOT consult DAC descriptor profiles — the
     * intermediate rate is consumed by the resampler at the session layer
     * (via `TransformationFactory.applyIfNeeded`), not by the DAC directly.
     *
     * This is a pure function of [dsdRate] and is therefore deterministic and
     * JVM-testable in isolation. Results:
     *  - DSD64  → 352,800 Hz (ratio 8; DSD64 → 705,600 needs ratio 4 which
     *                         fails the byte-step constraint)
     *  - DSD128 → 705,600 Hz (ratio 8)
     *  - DSD256 → 705,600 Hz (ratio 16)
     *  - DSD512 → 705,600 Hz (ratio 32)
     *  - DSD1024 → 705,600 Hz (ratio 64)
     *  - DSD2048 → 705,600 Hz (ratio 128)
     *
     * The returned rate becomes the decimator's `targetOutputRateHz` at both
     * DSD→PCM build sites in `PlaybackEngine`. When this rate equals the
     * session's `ctx.spec.sampleRateHz` (chosen by [selectPcmFallbackRateHz]
     * via the regime classifier), admission sees no mismatch and the resampler
     * is skipped. When the rates differ, admission inserts
     * the resampler via the existing `RESAMPLE` transformation path, bridging
     * the intermediate-to-output gap.
     *
     * @see DsdRate
     * @see selectPcmFallbackRateHz
     */
    internal fun selectDsdIntermediateRateHz(dsdRate: DsdRate): Int {
        val candidates = listOf(705_600, 352_800, 176_400, 88_200, 44_100)
        return candidates.first { rate ->
            val ratio = (dsdRate.bitRateHz / rate).toInt()
            ratio >= 8 && ratio % 8 == 0
        }
    }

    /**
     * Log individual exclusions for diagnostic trail.
     */
    private fun logExclusions(
        profiles: List<DescriptorProfile>,
        result: RegimeAdmissionFilter.AdmissionResult,
        quirkProfile: DeviceQuirkProfile,
        requestedSampleRateHz: Int,
        requestedChannelCount: Int,
        log: MutableList<String>,
    ) {
        for (profile in profiles) {
            val reason = diagnoseExclusion(profile, quirkProfile, requestedSampleRateHz, requestedChannelCount)
            if (reason != null) {
                log.add("Admission: Alt ${profile.alternateSetting} excluded ($reason)")
            }
        }
    }

    /**
     * Diagnose why a specific profile was excluded.
     * Returns null if the profile was admitted.
     */
    private fun diagnoseExclusion(
        profile: DescriptorProfile,
        quirkProfile: DeviceQuirkProfile,
        requestedSampleRateHz: Int,
        requestedChannelCount: Int,
    ): String? {
        if (profile.alternateSetting in quirkProfile.blacklistedAlternateSettings) {
            return "BLACKLISTED"
        }
        // Diagnostic mirror of the binder's Stage 3 reachability vocabulary (De Morgan of
        // `discrete-member OR in-range`). Must match RegimeAdmissionFilter exactly or it
        // reports NO_SAMPLE_RATE_MATCH for a rate the binder actually admitted (a lying
        // exclusion log).
        if (requestedSampleRateHz !in profile.sampleRates &&
            profile.continuousRange?.contains(requestedSampleRateHz) != true) {
            return "NO_SAMPLE_RATE_MATCH"
        }
        if (profile.channelCount != 0 && profile.channelCount != requestedChannelCount) {
            return "NO_CHANNEL_MATCH"
        }
        if (RegimeAdmissionFilter.inferPayloadFormat(profile.subslotSize, profile.bitResolution) == null) {
            return "NO_KNOWN_PACKER"
        }
        // Packet geometry check — the ONE predicate (same law as admission Stage 6)
        if (!com.voxmachinaaudio.player.audio.UsbIsoMath.packetGeometryFits(profile, requestedSampleRateHz, requestedChannelCount)) {
            return "PACKET_GEOMETRY_EXCEEDED"
        }
        return null
    }
}

/**
 * Select the PCM **session output rate** for a DSD source that must be decimated
 * to PCM — either because no DSD transport path exists (cascade exhaustion) or
 * because the session requires float-domain processing (DSD Structural Fallback,
 * evaluated at session-build time in [com.voxmachinaaudio.player.engine.PlaybackEngine]).
 *
 * This is the rate that becomes `ctx.spec.sampleRateHz` — i.e. the rate the
 * DAC will actually receive over USB.
 *
 * Top-level in the `regime` package (single source of truth). Both
 * [RegimeClassifier] (cascade-exhaustion path) and
 * `PlaybackEngine.maybeOverrideDsdSpecForDsp` (DSP-forced path) consume this
 * same implementation — no duplicate exists anywhere in the codebase.
 *
 * This function returns the DAC's cross-family output rate, which may differ from the
 * decimator's byte-aligned intermediate rate. The two-stage path closes
 * the gap via the resampler inserted at session assembly by
 * `TransformationFactory.applyIfNeeded` when admission observes
 * `source.sampleRateHz ≠ spec.sampleRateHz`. Decimator configuration
 * flows through [RegimeClassifier.selectDsdIntermediateRateHz] at the
 * build sites; this function is strictly for session-output-rate selection.
 *
 * Selection rule:
 *  1. Compute the decimator's intermediate rate via
 *     [RegimeClassifier.selectDsdIntermediateRateHz] — pure function of DSD rate.
 *  2. If the DAC natively advertises the intermediate rate, **return
 *     the intermediate directly**. This short-circuit keeps the
 *     single-stage path on 44.1 kHz-family-complete DACs (e.g. TC44Grip):
 *     admission sees matching rates and the resampler is skipped. Also satisfies
 *     `NativeResamplingPcmSource`'s init-block contract that source rate
 *     ≠ target rate by ensuring resampling only engages when the rates differ.
 *  3. Otherwise return `advertisedRates.max()` — the DAC's highest
 *     advertised rate across all families. The resampler then bridges
 *     intermediate → max at the session layer. No artificial cap.
 *
 * Returns `null` only when the DAC advertises no PCM rates at all
 * (`advertisedRates.isEmpty()`). The caller must surface this as an
 * explicit `DSD_NO_FALLBACK_RATE` rejection (Charter Anti-Pattern 1:
 * no silent fallback). Any DAC that advertises at least one PCM rate is accepted.
 *
 * @see DsdRate
 * @see RegimeClassifier.selectDsdIntermediateRateHz
 * @see TrackRejectionReason.DSD_NO_FALLBACK_RATE
 */
internal fun selectPcmFallbackRateHz(
    dsdRate: DsdRate,
    profiles: List<DescriptorProfile>,
): Int? {
    // Reachability vocabulary: discrete rates PLUS continuous-range bounds (continuous-range
    // completeness: USB Audio Data Formats 1.0 §2.2.5, Table 2-2, a different document from
    // USB Audio 1.0). A continuous endpoint serves any rate in [lower, upper]; include the
    // bounds in the candidate union.
    val advertisedRates: Set<Int> = profiles.flatMapTo(HashSet()) {
        it.sampleRates + listOfNotNull(it.continuousRange?.first, it.continuousRange?.last)
    }
    if (advertisedRates.isEmpty()) return null
    // Short-circuit: if the DAC natively advertises the
    // decimator's intermediate rate, hand it back directly. Admission
    // will see matching source/spec rates and skip the resampler. This is
    // the hot path for 44.1 kHz-family-complete DACs like TC44Grip and
    // it keeps the single-stage path on those devices.
    // A continuous endpoint that spans the intermediate rate serves it directly too.
    val intermediateRateHz = RegimeClassifier.selectDsdIntermediateRateHz(dsdRate)
    if (intermediateRateHz in advertisedRates ||
        profiles.any { it.continuousRange?.contains(intermediateRateHz) == true }) {
        return intermediateRateHz
    }
    // Otherwise the resampler crosses the family boundary. Return the
    // DAC's highest advertised rate regardless of family — the two-stage
    // resampling path handles the rate conversion at the session layer.
    return advertisedRates.max()
}

/**
 * The one spelling of "the listener's posture is Wide" for the classifier.
 * Keyed on the listener's policy ([RegimeClassifier.classify]'s `userPolicy`), which is kept
 * equal to the stamped `policy` of every selection this file returns.
 */
private fun isWide(userPolicy: FidelityPolicy): Boolean = userPolicy == FidelityPolicy.WIDE

/**
 * The outcome of [dsdPcmFallbackRate]: the PCM rate a DSD source is decimated to, or the typed reason none can be named.
 * [Rate.wideDepthBits] is the Wide pair's depth (null = Auto, and for every non-Wide rate).
 */
internal sealed interface DsdPcmFallbackRate {
    data class Rate(val rateHz: Int, val wideDepthBits: Int? = null) : DsdPcmFallbackRate
    data class Refused(val reason: TrackRejectionReason) : DsdPcmFallbackRate
}

/**
 * The one rule for the PCM rate a DSD source falls back to, asked by the
 * classifier's PcmFallback arms and by the dispatcher's DSP-forced fallback (`buildDsdPcmFallbackRegimeCore`), so
 * the two cannot name different rates or different refusals for the same case.
 *
 * - WIDE: the Wide pair ([resolveWideOutputPair] over [wideOutputTarget], [scanBaselineRateHz] and [refusedRatesHz]).
 *   With no scan baseline there is no pair: refused [wideNoBaselineDsdReason].
 * - Every other policy: [selectPcmFallbackRateHz], which is the decimator's intermediate rate when the DAC
 *   advertises it (or a continuous range spans it), else the DAC's highest advertised rate; a DAC that advertises
 *   none is refused [TrackRejectionReason.DSD_NO_FALLBACK_RATE]. Under Source Matching a `ForcePcm` or
 *   `ForceDoPCeiling` override names its own fallback rate in the classifier's routing, before this rule is asked.
 *
 * [policy] is the listener's policy (`userPolicy`). Pure.
 */
internal fun dsdPcmFallbackRate(
    policy: FidelityPolicy,
    dsdRate: DsdRate,
    profiles: List<DescriptorProfile>,
    wideOutputTarget: WideOutputTarget,
    refusedRatesHz: Set<Int>,
    scanBaselineRateHz: Int?,
): DsdPcmFallbackRate {
    if (isWide(policy)) {
        val baselineRateHz = scanBaselineRateHz
            ?: return DsdPcmFallbackRate.Refused(wideNoBaselineDsdReason(profiles))
        val pair = resolveWideOutputPair(wideOutputTarget, baselineRateHz, refusedRatesHz)
        return DsdPcmFallbackRate.Rate(pair.rateHz, pair.depthBits)
    }
    val rateHz = selectPcmFallbackRateHz(dsdRate, profiles)
        ?: return DsdPcmFallbackRate.Refused(TrackRejectionReason.DSD_NO_FALLBACK_RATE)
    return DsdPcmFallbackRate.Rate(rateHz)
}

/**
 * The reason a runtime Wide classify reports for an admission rejection. Wide plays
 * every source on the one wire at the Wide pair, so a channel or sample-rate rejection there is the Wide output choice
 * meeting the DAC ([TrackRejectionReason.WIDE_OUTPUT_TARGET_CONFLICT], whose copy names that choice and no device) - never
 * "the DAC does not support N channels", which blames the DAC for a shape the source was conformed away from. [wideStereoRule]
 * is true only on the runtime Wide classify, never the scan probe; every other reason, and every other policy, is returned unchanged.
 */
internal fun wideRejectionReason(wideStereoRule: Boolean, reason: TrackRejectionReason): TrackRejectionReason =
    if (wideStereoRule && (reason == TrackRejectionReason.NO_CHANNEL_MATCH || reason == TrackRejectionReason.NO_SAMPLE_RATE_MATCH))
        TrackRejectionReason.WIDE_OUTPUT_TARGET_CONFLICT else reason

/**
 * The reason a Wide DSD source is refused when there is no scan baseline to name the pair from:
 * never "no PCM output" on an unread or PCM-bearing list. An empty list is unread ([TrackRejectionReason.NO_PROFILES_AVAILABLE]);
 * a list of RAW-only alternates offers no PCM ([TrackRejectionReason.WIDE_NO_PCM_OUTPUT], [dacOffersNoPcmOutput]); otherwise
 * the DAC offers PCM but no pair can be named ([TrackRejectionReason.WIDE_OUTPUT_TARGET_CONFLICT]). Pure.
 */
internal fun wideNoBaselineDsdReason(profiles: List<DescriptorProfile>): TrackRejectionReason = when {
    profiles.isEmpty() -> TrackRejectionReason.NO_PROFILES_AVAILABLE
    dacOffersNoPcmOutput(profiles) -> TrackRejectionReason.WIDE_NO_PCM_OUTPUT
    else -> TrackRejectionReason.WIDE_OUTPUT_TARGET_CONFLICT
}
