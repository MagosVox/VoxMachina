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
import com.voxmachinaaudio.player.audio.TransportBudget
import com.voxmachinaaudio.player.audio.UsbIsoMath
import com.voxmachinaaudio.player.audio.device.DeviceQuirkProfile

/**
 * Evaluates alternate settings against hard constraints.
 *
 * Purely eliminative — no preferences, no scoring, no soft-allow.
 * A candidate either survives ALL constraints or is excluded.
 * Stages are sequential; short-circuit on empty.
 *
 * Charter Laws:
 * - B1 (Admission explicit): outcome is admitted / excluded — binary, no gray zone.
 * - B2 (Reasons named): first stage producing zero survivors names the rejection reason.
 * - I.1 (Build for truth): no "probably fine" — every constraint is hard.
 * - I.2 (Policy precedes runtime): admission runs before streaming begins.
 * - VI.1 (No silent fallback): empty candidate pool → named rejection, never silent.
 * - Dev1 (Scanner truth only): admission evaluates descriptor truth from real bytes.
 *
 * Seven sequential stages:
 * 1. Empty check → [NO_PROFILES_AVAILABLE]
 * 2. Blacklist → [ALL_EXCLUDED_BY_BLACKLIST]
 * 3. Sample rate → [NO_SAMPLE_RATE_MATCH]
 * 4. Channel count → [NO_CHANNEL_MATCH]
 * 5. Packer availability → [NO_KNOWN_PACKER]
 * 6. Packet geometry → [PACKET_GEOMETRY_EXCEEDED]
 * 7. Resource budget → [INSUFFICIENT_BUFFER_HEADROOM]
 *
 * Pure Kotlin. No Android dependencies. JVM-testable.
 */
object RegimeAdmissionFilter {

    /**
     * Result of admission filtering.
     *
     * @property admitted Candidates that survived all stages.
     * @property excluded Total number of profiles eliminated across all stages.
     * @property rejectionReason Non-null iff [admitted] is empty — names the
     *   first stage that produced zero survivors.
     */
    data class AdmissionResult(
        val admitted: List<TransportRegimeCandidate>,
        val excluded: Int,
        val rejectionReason: TrackRejectionReason?,
    )

    /**
     * Admit profiles through sequential elimination stages.
     *
     * Each stage removes what is unlawful. What survives is the candidate pool.
     * Returns [AdmissionResult] — never null, never throws.
     */
    fun admit(
        profiles: List<DescriptorProfile>,
        requestedSampleRateHz: Int,
        requestedChannelCount: Int,
        quirkProfile: DeviceQuirkProfile,
    ): AdmissionResult {
        // Stage 1: Empty check
        if (profiles.isEmpty()) {
            return AdmissionResult(
                admitted = emptyList(),
                excluded = 0,
                rejectionReason = TrackRejectionReason.NO_PROFILES_AVAILABLE,
            )
        }

        val totalInput = profiles.size

        // Stage 2: Blacklist
        val afterBlacklist = profiles.filter {
            it.alternateSetting !in quirkProfile.blacklistedAlternateSettings
        }
        if (afterBlacklist.isEmpty()) {
            return AdmissionResult(
                admitted = emptyList(),
                excluded = totalInput,
                rejectionReason = TrackRejectionReason.ALL_EXCLUDED_BY_BLACKLIST,
            )
        }

        // Stage 2b: Format type — exclude RAW_DATA (DSD native) alts from PCM admission.
        // RAW_DATA alts are for DSD native transport only; PCM data produces silence.
        val afterFormatType = afterBlacklist.filter {
            it.formatType != DescriptorProfile.FORMAT_TYPE_RAW_DATA
        }
        if (afterFormatType.isEmpty()) {
            return AdmissionResult(
                admitted = emptyList(),
                excluded = totalInput,
                rejectionReason = TrackRejectionReason.NO_EXACT_REGIME,
            )
        }

        // Stage 3: Sample rate. The binder; shares the classifier's reachability vocabulary —
        // a rate is admissible iff discrete-set membership OR within a continuous range
        // (continuous-range completeness: USB Audio Data Formats 1.0 §2.2.5, Table 2-2 -- a
        // different document from USB Audio 1.0).
        val afterRate = afterFormatType.filter {
            requestedSampleRateHz in it.sampleRates ||
                it.continuousRange?.contains(requestedSampleRateHz) == true
        }
        if (afterRate.isEmpty()) {
            return AdmissionResult(
                admitted = emptyList(),
                excluded = totalInput - afterRate.size,
                rejectionReason = TrackRejectionReason.NO_SAMPLE_RATE_MATCH,
            )
        }

        // Stage 4: Channel count (channelCount=0 passes — UAC2 "unspecified" convention)
        val afterChannel = afterRate.filter {
            it.channelCount == 0 || it.channelCount == requestedChannelCount
        }
        if (afterChannel.isEmpty()) {
            return AdmissionResult(
                admitted = emptyList(),
                excluded = totalInput - afterChannel.size,
                rejectionReason = TrackRejectionReason.NO_CHANNEL_MATCH,
            )
        }

        // Stage 5: Packer availability — infer payload format
        val withFormat = afterChannel.mapNotNull { profile ->
            val format = inferPayloadFormat(profile.subslotSize, profile.bitResolution)
            if (format != null) {
                TransportRegimeCandidate(profile = profile, payloadFormat = format)
            } else null
        }
        if (withFormat.isEmpty()) {
            return AdmissionResult(
                admitted = emptyList(),
                excluded = totalInput - withFormat.size,
                rejectionReason = TrackRejectionReason.NO_KNOWN_PACKER,
            )
        }

        // Stage 6: Packet geometry — largest possible packet must fit in maxPacketSize.
        // For fractional rates (e.g. 44100/8000 = 5.5125 frames/packet), the transport
        // alternates between floor (5) and ceiling (6) frames. Admission checks ceiling.
        val afterGeometry = withFormat.filter { candidate ->
            UsbIsoMath.packetGeometryFits(candidate.profile, requestedSampleRateHz, requestedChannelCount)
        }
        if (afterGeometry.isEmpty()) {
            return AdmissionResult(
                admitted = emptyList(),
                excluded = totalInput - afterGeometry.size,
                rejectionReason = TrackRejectionReason.PACKET_GEOMETRY_EXCEEDED,
            )
        }

        // Stage 7: Resource budget — byte-capped decode buffer must provide minimum headroom.
        // Uses worst-case float domain (4 bytes/sample) for buffer cost estimation.
        val afterResource = afterGeometry.filter { candidate ->
            val bufferBytesPerFrame = requestedChannelCount * 4  // worst case: float domain
            val timeBasedFrames = requestedSampleRateHz.toLong() * TransportBudget.TARGET_DECODE_BUFFER_SECONDS
            val byteCapFrames = TransportBudget.MAX_DECODE_BUFFER_BYTES.toLong() / bufferBytesPerFrame
            val decodeBufferMs = minOf(timeBasedFrames, byteCapFrames) * 1000 / requestedSampleRateHz
            decodeBufferMs >= TransportBudget.MIN_VIABLE_BUFFER_MS
        }
        if (afterResource.isEmpty()) {
            return AdmissionResult(
                admitted = emptyList(),
                excluded = totalInput - afterResource.size,
                rejectionReason = TrackRejectionReason.INSUFFICIENT_BUFFER_HEADROOM,
            )
        }

        return AdmissionResult(
            admitted = afterResource,
            excluded = totalInput - afterResource.size,
            rejectionReason = null,
        )
    }

    /**
     * Mechanical mapping from descriptor truth to wire format.
     *
     * No policy, no preference. Returns null for unknown combinations.
     * Extracted from [TransportPolicy.inferPayloadFormat].
     *
     * **Producer-side contract.**
     *
     * This function MUST NEVER emit a Faithful Container family token: `S16_IN_S24_3LE`,
     * `S16_IN_4BYTE_SUBSLOT`, or any future WL-FC*N* payload token. Such tokens arise only via
     * Seam 1 candidate-level rewrite at [RegimeClassifier] under `policy == BIT_PERFECT`. A future
     * implementer who teaches `inferPayloadFormat` to emit these tokens directly silently lifts
     * the BP-policy gate that gates Cases B/C/D without a compile-time signal.
     *
     * Returns null for unknown `(subslotSize, bitResolution)` combinations.
     */
    fun inferPayloadFormat(subslotSize: Int, bitResolution: Int): PayloadFormat? {
        return when {
            subslotSize == 2 && bitResolution <= 16 -> PayloadFormat.S16_LE
            subslotSize == 3 && bitResolution == 24 -> PayloadFormat.S24_3LE
            subslotSize == 4 && bitResolution == 24 -> PayloadFormat.S24_IN_32
            subslotSize == 4 && bitResolution == 32 -> PayloadFormat.S32_LE
            else -> null
        }
    }
}
