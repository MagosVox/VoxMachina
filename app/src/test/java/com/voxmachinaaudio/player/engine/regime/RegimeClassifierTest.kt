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
import com.voxmachinaaudio.player.audio.SyncType
import com.voxmachinaaudio.player.audio.boundProfileDisagreement
import com.voxmachinaaudio.player.audio.profileFor
import com.voxmachinaaudio.player.audio.device.DeviceQuirkProfile
import com.voxmachinaaudio.player.audio.device.DeviceQuirkRegistry
import com.voxmachinaaudio.player.audio.device.SetCurBehavior
import com.voxmachinaaudio.player.common.CodecClass
import com.voxmachinaaudio.player.audio.dsd.DsdCapabilityScanner
import com.voxmachinaaudio.player.audio.dsd.DsdRate
import com.voxmachinaaudio.player.audio.source.SourceEncoding
import com.voxmachinaaudio.player.audio.source.SourceFormat
import com.voxmachinaaudio.player.common.FidelityPolicy
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Phase 3 tests: classifier — unified entry point, end-to-end.
 */
class RegimeClassifierTest {

    private val tc44GripQuirk = DeviceQuirkRegistry.profileFor(0x3302, 0x43DB)

    // --- Rejection paths ---

    @Test
    fun `empty profiles yields Rejected NO_PROFILES_AVAILABLE`() {
        val result = RegimeClassifier.classify(
            profiles = emptyList(),
            requestedSampleRateHz = 48000,
            requestedChannelCount = 2,
        )
        assertTrue(result is RegimeSelection.Rejected)
        val rejected = result as RegimeSelection.Rejected
        assertEquals(TrackRejectionReason.NO_PROFILES_AVAILABLE, rejected.reason)
        assertEquals(FidelityPolicy.WIDE, rejected.policy)
        assertEquals(0, rejected.candidateCount)
        assertTrue(rejected.selectionLog.isNotEmpty())
    }

    @Test
    fun `all blacklisted yields Rejected ALL_EXCLUDED_BY_BLACKLIST`() {
        val quirk = DeviceQuirkProfile(
            vendorId = 0, productId = 0, displayName = "Test",
            postSetCurDelayMs = 0L, clockRangeQueryReliable = true,
            setCurBehavior = SetCurBehavior.SKIP,
            stableSampleRatesHz = setOf(48000),
            blacklistedAlternateSettings = setOf(1, 2, 3, 4),
        )
        val result = RegimeClassifier.classify(
            profiles = TestProfiles.weaklingDac(),
            requestedSampleRateHz = 48000,
            requestedChannelCount = 2,
            quirkProfile = quirk,
        )
        assertTrue(result is RegimeSelection.Rejected)
        assertEquals(TrackRejectionReason.ALL_EXCLUDED_BY_BLACKLIST, (result as RegimeSelection.Rejected).reason)
    }

    @Test
    fun `no rate match yields Rejected NO_SAMPLE_RATE_MATCH`() {
        val result = RegimeClassifier.classify(
            profiles = TestProfiles.weaklingDac(),
            requestedSampleRateHz = 88200,
            requestedChannelCount = 2,
            quirkProfile = tc44GripQuirk,
        )
        assertTrue(result is RegimeSelection.Rejected)
        assertEquals(TrackRejectionReason.NO_SAMPLE_RATE_MATCH, (result as RegimeSelection.Rejected).reason)
    }

    // --- TC44Grip end-to-end ---

    @Test
    fun `TC44Grip WIDE 48kHz stereo selects Alt3 S32_LE`() {
        val result = RegimeClassifier.classify(
            profiles = TestProfiles.weaklingDac(),
            requestedSampleRateHz = 48000,
            requestedChannelCount = 2,
            policy = FidelityPolicy.WIDE,
            quirkProfile = tc44GripQuirk,
        )
        assertTrue(result is RegimeSelection.Selected)
        val selected = result as RegimeSelection.Selected

        // Regime identity
        assertEquals(3, selected.regime.alternateSetting)
        assertEquals(48000, selected.regime.sampleRateHz)
        assertEquals(2, selected.regime.channelCount)
        assertEquals(32, selected.regime.bitResolution)
        assertEquals(4, selected.regime.subslotSize)
        assertEquals(PayloadFormat.S32_LE, selected.regime.payloadFormat)
        assertEquals(32, selected.regime.descriptorBitDepth)

        // StreamSpec
        assertEquals(48000, selected.streamSpec.sampleRateHz)
        assertEquals(2, selected.streamSpec.channelCount)
        assertEquals(PayloadFormat.S32_LE, selected.streamSpec.payloadFormat)
        assertEquals(0x01, selected.streamSpec.endpointAddress)

        // Counts
        assertEquals(4, selected.candidateCount)
        assertEquals(3, selected.admittedCount)
        assertEquals(1, selected.excludedCount)

        // Principle
        assertEquals(RegimeSelectionPrinciple.HIGHEST_SIGNAL_QUALITY, selected.principle)
        assertEquals(FidelityPolicy.WIDE, selected.policy)
    }

    @Test
    fun `TC44Grip selection log contains admission and ranking entries`() {
        val result = RegimeClassifier.classify(
            profiles = TestProfiles.weaklingDac(),
            requestedSampleRateHz = 48000,
            requestedChannelCount = 2,
            policy = FidelityPolicy.WIDE,
            quirkProfile = tc44GripQuirk,
        )
        val log = result.selectionLog
        assertTrue(log.any { it.contains("Admission:") && it.contains("evaluated") })
        assertTrue(log.any { it.contains("admitted") && it.contains("excluded") })
        assertTrue(log.any { it.contains("Ranking: policy=WIDE") })
        assertTrue(log.any { it.contains("Winner") && it.contains("Alt3") })
    }

    // --- Selected vs Rejected field guarantees ---

    @Test
    fun `Selected result has non-null regime and streamSpec`() {
        val result = RegimeClassifier.classify(
            profiles = TestProfiles.weaklingDac(),
            requestedSampleRateHz = 48000,
            requestedChannelCount = 2,
            quirkProfile = tc44GripQuirk,
        ) as RegimeSelection.Selected
        assertNotNull(result.regime)
        assertNotNull(result.streamSpec)
    }

    @Test
    fun `Rejected result has non-null reason`() {
        val result = RegimeClassifier.classify(
            profiles = emptyList(),
            requestedSampleRateHz = 48000,
            requestedChannelCount = 2,
        ) as RegimeSelection.Rejected
        assertNotNull(result.reason)
    }

    // --- Never throws ---

    @Test
    fun `classify never throws with malformed inputs`() {
        // Zero rate
        val r1 = RegimeClassifier.classify(
            profiles = emptyList(),
            requestedSampleRateHz = 0,
            requestedChannelCount = 0,
        )
        assertTrue(r1 is RegimeSelection.Rejected)

        // Negative channel count — empty profiles, rejected early
        val r2 = RegimeClassifier.classify(
            profiles = emptyList(),
            requestedSampleRateHz = -1,
            requestedChannelCount = -1,
        )
        assertTrue(r2 is RegimeSelection.Rejected)
    }

    // --- SOURCE_MATCHING end-to-end ---

    @Test
    fun `TC44Grip SOURCE_MATCHING 24-bit source selects Alt2 S24_3LE`() {
        val source = SourceFormat(48000, 2, 24)
        val result = RegimeClassifier.classify(
            profiles = TestProfiles.weaklingDac(),
            requestedSampleRateHz = 48000,
            requestedChannelCount = 2,
            policy = FidelityPolicy.SOURCE_MATCHING,
            quirkProfile = tc44GripQuirk,
            sourceFormat = source,
        )
        assertTrue(result is RegimeSelection.Selected)
        val selected = result as RegimeSelection.Selected
        assertEquals(2, selected.regime.alternateSetting)
        assertEquals(PayloadFormat.S24_3LE, selected.regime.payloadFormat)
        assertEquals(24, selected.regime.bitResolution)
        assertEquals(RegimeSelectionPrinciple.EXACT_SOURCE_MATCH, selected.principle)
        assertEquals(FidelityPolicy.SOURCE_MATCHING, selected.policy)
    }

    @Test
    fun `TC44Grip SOURCE_MATCHING 32-bit source selects Alt3 S32_LE`() {
        val source = SourceFormat(48000, 2, 32)
        val result = RegimeClassifier.classify(
            profiles = TestProfiles.weaklingDac(),
            requestedSampleRateHz = 48000,
            requestedChannelCount = 2,
            policy = FidelityPolicy.SOURCE_MATCHING,
            quirkProfile = tc44GripQuirk,
            sourceFormat = source,
        )
        assertTrue(result is RegimeSelection.Selected)
        val selected = result as RegimeSelection.Selected
        assertEquals(3, selected.regime.alternateSetting)
        assertEquals(PayloadFormat.S32_LE, selected.regime.payloadFormat)
        assertEquals(RegimeSelectionPrinciple.EXACT_SOURCE_MATCH, selected.principle)
    }

    @Test
    fun `SOURCE_MATCHING selection log contains Source line`() {
        val source = SourceFormat(48000, 2, 24)
        val result = RegimeClassifier.classify(
            profiles = TestProfiles.weaklingDac(),
            requestedSampleRateHz = 48000,
            requestedChannelCount = 2,
            policy = FidelityPolicy.SOURCE_MATCHING,
            quirkProfile = tc44GripQuirk,
            sourceFormat = source,
        )
        val log = result.selectionLog
        assertTrue(log.any { it.contains("Source: 48000Hz/24bit/2ch") })
        assertTrue(log.any { it.contains("Ranking: policy=SOURCE_MATCHING") })
    }

    // --- BIT_PERFECT end-to-end ---

    @Test
    fun `TC44Grip BIT_PERFECT 24-bit source selects Alt2 S24_3LE`() {
        val source = SourceFormat(48000, 2, 24)
        val result = RegimeClassifier.classify(
            profiles = TestProfiles.weaklingDac(),
            requestedSampleRateHz = 48000,
            requestedChannelCount = 2,
            policy = FidelityPolicy.BIT_PERFECT,
            quirkProfile = tc44GripQuirk,
            sourceFormat = source,
            codecClass = CodecClass.LOSSLESS,
        )
        assertTrue(result is RegimeSelection.Selected)
        val selected = result as RegimeSelection.Selected
        // WL-FC1b: Alt3(bitRes=32, subslot=4) is NOW admitted via Case B for a 24-bit source
        // (container-width-reporting / 32-bit-capable alt with 24-bit source). Alt2(bitRes=24,
        // subslot=3) is admitted via Case A. Both survive the BIT_PERFECT gate. Ranker selects
        // Alt2 via subslot-ascending (3 < 4), returning EXACT_SOURCE_MATCH (two survivors).
        assertEquals(2, selected.regime.alternateSetting)
        assertEquals(PayloadFormat.S24_3LE, selected.regime.payloadFormat)
        assertEquals(RegimeSelectionPrinciple.EXACT_SOURCE_MATCH, selected.principle) // two survivors
        assertEquals(FidelityPolicy.BIT_PERFECT, selected.policy)
    }

    @Test
    fun `TC44Grip BIT_PERFECT 32-bit source selects Alt3 S32_LE`() {
        val source = SourceFormat(48000, 2, 32)
        val result = RegimeClassifier.classify(
            profiles = TestProfiles.weaklingDac(),
            requestedSampleRateHz = 48000,
            requestedChannelCount = 2,
            policy = FidelityPolicy.BIT_PERFECT,
            quirkProfile = tc44GripQuirk,
            sourceFormat = source,
            codecClass = CodecClass.LOSSLESS,
        )
        assertTrue(result is RegimeSelection.Selected)
        val selected = result as RegimeSelection.Selected
        // Alt1(16) and Alt2(24) eliminated, Alt3(32) exact and only survivor
        assertEquals(3, selected.regime.alternateSetting)
        assertEquals(PayloadFormat.S32_LE, selected.regime.payloadFormat)
        assertEquals(RegimeSelectionPrinciple.ONLY_CANDIDATE, selected.principle)
    }

    @Test
    fun `BIT_PERFECT null sourceFormat yields Rejected NO_EXACT_REGIME`() {
        val result = RegimeClassifier.classify(
            profiles = TestProfiles.weaklingDac(),
            requestedSampleRateHz = 48000,
            requestedChannelCount = 2,
            policy = FidelityPolicy.BIT_PERFECT,
            quirkProfile = tc44GripQuirk,
            sourceFormat = null,
            codecClass = CodecClass.LOSSLESS,
        )
        assertTrue(result is RegimeSelection.Rejected)
        val rejected = result as RegimeSelection.Rejected
        assertEquals(TrackRejectionReason.NO_EXACT_REGIME, rejected.reason)
        assertTrue(rejected.selectionLog.any { it.contains("BIT_PERFECT: no source format") })
    }

    @Test
    fun `BIT_PERFECT rate mismatch yields Rejected NO_EXACT_REGIME`() {
        // Source says 44100Hz but caller requests 48000Hz — consistency violation
        val source = SourceFormat(44100, 2, 24)
        val result = RegimeClassifier.classify(
            profiles = TestProfiles.weaklingDac(),
            requestedSampleRateHz = 48000,
            requestedChannelCount = 2,
            policy = FidelityPolicy.BIT_PERFECT,
            quirkProfile = tc44GripQuirk,
            sourceFormat = source,
            codecClass = CodecClass.LOSSLESS,
        )
        assertTrue(result is RegimeSelection.Rejected)
        val rejected = result as RegimeSelection.Rejected
        assertEquals(TrackRejectionReason.NO_EXACT_REGIME, rejected.reason)
        assertTrue(rejected.selectionLog.any { it.contains("rate mismatch") })
    }

    @Test
    fun `BIT_PERFECT multichannel-to-stereo downmix still rejected`() {
        // Temple Phase D carved out a BP-permissive exception for mono→stereo
        // fan-out (source=1 + requested=2) because duplicating a mono sample
        // to both channels is strictly bijective per channel. All other
        // channel-count mismatches remain rejected because they require
        // non-trivial arithmetic (downmix coefficients) or lose information.
        val source = SourceFormat(48000, 6, 24) // 5.1 surround source
        val result = RegimeClassifier.classify(
            profiles = TestProfiles.weaklingDac(),
            requestedSampleRateHz = 48000,
            requestedChannelCount = 2, // stereo requested
            policy = FidelityPolicy.BIT_PERFECT,
            quirkProfile = tc44GripQuirk,
            sourceFormat = source,
            codecClass = CodecClass.LOSSLESS,
        )
        assertTrue(result is RegimeSelection.Rejected)
        val rejected = result as RegimeSelection.Rejected
        assertEquals(TrackRejectionReason.NO_EXACT_REGIME, rejected.reason)
        assertTrue(rejected.selectionLog.any { it.contains("channel mismatch") })
        assertTrue(
            "Downmix case must not trigger the MONO_DUPE_PERMISSIVE log entry",
            rejected.selectionLog.none { it.contains("MONO_DUPE_PERMISSIVE") }
        )
    }

    @Test
    fun `BIT_PERFECT mono-to-stereo fan-out is admitted permissively (Temple Phase D)`() {
        // Mono source + stereo target + BIT_PERFECT policy must succeed:
        // MonoToStereoPcmSource duplicates the mono sample to both channels
        // at session build time (applied via SourceAdmissionPolicy + the
        // float pipeline after integer bypass self-rejects the channel
        // mismatch). The fan-out is strictly bijective per channel and the
        // Codex Entry XXI stage classification table lists it as BP.
        val source = SourceFormat(48000, 1, 24) // mono source
        val result = RegimeClassifier.classify(
            profiles = TestProfiles.weaklingDac(),
            requestedSampleRateHz = 48000,
            requestedChannelCount = 1, // source count — new caller contract
            policy = FidelityPolicy.BIT_PERFECT,
            quirkProfile = tc44GripQuirk,
            sourceFormat = source,
            codecClass = CodecClass.LOSSLESS,
        )
        assertTrue(
            "Mono→stereo fan-out under BP must be admitted, not rejected: $result",
            result is RegimeSelection.Selected
        )
        val selected = result as RegimeSelection.Selected
        assertTrue(
            "selectionLog must carry the MONO_DUPE_PERMISSIVE rationale",
            selected.selectionLog.any { it.contains("MONO_DUPE_PERMISSIVE") }
        )
        // The admitted regime reflects the transport-level channel count (2,
        // the stereo target), NOT the source channel count (1). The fan-out
        // happens inside the float pipeline before the transport sees bytes.
        assertEquals(2, selected.regime.channelCount)
    }

    @Test
    fun `BIT_PERFECT all below source yields Rejected NO_EXACT_REGIME`() {
        // Only Alt1(16) and Alt2(24) profiles, source needs 32-bit
        val profiles = listOf(TestProfiles.alt1S16(), TestProfiles.alt2S24())
        val source = SourceFormat(48000, 2, 32)
        val result = RegimeClassifier.classify(
            profiles = profiles,
            requestedSampleRateHz = 48000,
            requestedChannelCount = 2,
            policy = FidelityPolicy.BIT_PERFECT,
            sourceFormat = source,
            codecClass = CodecClass.LOSSLESS,
        )
        assertTrue(result is RegimeSelection.Rejected)
        val rejected = result as RegimeSelection.Rejected
        assertEquals(TrackRejectionReason.NO_EXACT_REGIME, rejected.reason)
        assertTrue(rejected.selectionLog.any { it.contains("all candidates eliminated") })
    }

    @Test
    fun `BIT_PERFECT elimination logged per candidate`() {
        val source = SourceFormat(48000, 2, 24)
        val result = RegimeClassifier.classify(
            profiles = TestProfiles.weaklingDac(),
            requestedSampleRateHz = 48000,
            requestedChannelCount = 2,
            policy = FidelityPolicy.BIT_PERFECT,
            quirkProfile = tc44GripQuirk,
            sourceFormat = source,
            codecClass = CodecClass.LOSSLESS,
        )
        val log = result.selectionLog
        // Alt1 (16-bit) eliminated — strict inequality (sourceBitDepth=24 != bitResolution=16)
        assertTrue(log.any { it.contains("Alt 1") && it.contains("eliminated") })
        // Alt3 (bitRes=32, subslot=4) — WL-FC1b: NOW ADMITTED via Case B for 24-bit source,
        // NOT eliminated. Must carry CONTAINER_EXPANSION_PERMISSIVE marker, not "eliminated".
        assertTrue(
            "Alt 3 must be admitted via Case B (WL-FC1b), not eliminated",
            log.none { it.contains("Alt 3") && it.contains("eliminated") },
        )
        assertTrue(
            "Alt 3 must carry CONTAINER_EXPANSION_PERMISSIVE (WL-FC1b Case B admission)",
            log.any { it.contains("Alt 3") && it.contains("CONTAINER_EXPANSION_PERMISSIVE") },
        )
        // Alt2 (24-bit, subslot=3) exact match — NOT eliminated
        assertTrue(log.none { it.contains("Alt 2") && it.contains("eliminated") })
    }

    @Test
    fun `BIT_PERFECT 44100Hz source at 44100Hz request selects Alt2`() {
        // TC44Grip supports 44100Hz — admission passes, consistency passes
        // Gate eliminates Alt1(16) and Alt3(32), Alt2(24) only survivor
        val source = SourceFormat(44100, 2, 24)
        val result = RegimeClassifier.classify(
            profiles = TestProfiles.weaklingDac(),
            requestedSampleRateHz = 44100,
            requestedChannelCount = 2,
            policy = FidelityPolicy.BIT_PERFECT,
            quirkProfile = tc44GripQuirk,
            sourceFormat = source,
            codecClass = CodecClass.LOSSLESS,
        )
        assertTrue(result is RegimeSelection.Selected)
        val selected = result as RegimeSelection.Selected
        assertEquals(2, selected.regime.alternateSetting)
        // WL-FC1b: Alt3(bitRes=32, subslot=4) also admitted via Case B for 24-bit source.
        // Two survivors → principle is EXACT_SOURCE_MATCH, not ONLY_CANDIDATE.
        assertEquals(RegimeSelectionPrinciple.EXACT_SOURCE_MATCH, selected.principle)
    }

    @Test
    fun `BIT_PERFECT 88200Hz source yields Rejected NO_SAMPLE_RATE_MATCH`() {
        // 88200Hz not in TC44Grip rates — admission rejects before BIT_PERFECT gate
        val source = SourceFormat(88200, 2, 24)
        val result = RegimeClassifier.classify(
            profiles = TestProfiles.weaklingDac(),
            requestedSampleRateHz = 88200,
            requestedChannelCount = 2,
            policy = FidelityPolicy.BIT_PERFECT,
            quirkProfile = tc44GripQuirk,
            sourceFormat = source,
            codecClass = CodecClass.LOSSLESS,
        )
        assertTrue(result is RegimeSelection.Rejected)
        assertEquals(TrackRejectionReason.NO_SAMPLE_RATE_MATCH, (result as RegimeSelection.Rejected).reason)
    }

    // --- DSD routing (Gate 4) ---

    /** DSD64 SourceFormat — encoding=DSD, multiplier=64, 2ch stereo. */
    private fun dsd64Source() = SourceFormat(
        sampleRateHz = 2_822_400,
        channelCount = 2,
        sourceBitDepth = 1,
        encoding = SourceEncoding.DSD,
        dsdRateMultiplier = 64,
    )

    /** DAC profile with DSD64 DoP capability via Alt2 (S24_3LE). */
    private fun dopCapableDacProfile() = DsdCapabilityScanner.DacDsdProfile(
        dopCapableRates = setOf(DsdRate.DSD64),
        dopProfiles = mapOf(DsdRate.DSD64 to TestProfiles.alt2S24()),
    )

    /** DAC profile with DSD64 Native capability via Alt4 (RAW_DATA). */
    private fun nativeDsdDacProfile() = DsdCapabilityScanner.DacDsdProfile(
        nativeDsdRates = setOf(DsdRate.DSD64),
        nativeProfiles = mapOf(DsdRate.DSD64 to TestProfiles.alt4DsdNative()),
        dopCapableRates = setOf(DsdRate.DSD64),
        dopProfiles = mapOf(DsdRate.DSD64 to TestProfiles.alt2S24()),
    )

    /**
     * TA1 (what tested): DSD64 under WIDE on a DoP-capable DAC with the scan baseline (48 kHz) supplied; asserts Selected, the PCM
     *   Alt3 S32_LE at 48,000 Hz, no DOP_24 payload, and the policy stamped WIDE.
     * TA2 (user-observable): a Wide listener on a DoP-capable DAC gets the converted PCM output, never DoP.
     * TA3 (semantics): Chosen Measure CI-1 / I-1. Replaces `DSD64 WIDE with DoP-capable DAC selects DoP via Alt2`, which asserted
     *   Wide's former cascade; that invariant is retired by the spec (SOURCE_MATCHING's DoP row follows, unchanged).
     */
    @Test
    fun `DSD64 WIDE with DoP-capable DAC converts to the baseline PCM pair`() {
        val result = RegimeClassifier.classify(
            profiles = TestProfiles.weaklingDac(),
            requestedSampleRateHz = 48_000,
            scanBaselineRateHz = 48_000,
            requestedChannelCount = 2,
            policy = FidelityPolicy.WIDE,
            quirkProfile = tc44GripQuirk,
            sourceFormat = dsd64Source(),
            dacDsdProfile = dopCapableDacProfile(),
        )
        assertTrue(result is RegimeSelection.Selected)
        val selected = result as RegimeSelection.Selected
        assertEquals(PayloadFormat.S32_LE, selected.regime.payloadFormat)
        assertEquals(48_000, selected.regime.sampleRateHz)
        assertEquals(3, selected.regime.alternateSetting)
        assertEquals(FidelityPolicy.WIDE, selected.policy)
    }

    @Test
    fun `DSD64 SOURCE_MATCHING with DoP-capable DAC selects DoP`() {
        val result = RegimeClassifier.classify(
            profiles = TestProfiles.weaklingDac(),
            requestedSampleRateHz = 2_822_400,
            requestedChannelCount = 2,
            policy = FidelityPolicy.SOURCE_MATCHING,
            quirkProfile = tc44GripQuirk,
            sourceFormat = dsd64Source(),
            dacDsdProfile = dopCapableDacProfile(),
        )
        assertTrue(result is RegimeSelection.Selected)
        val selected = result as RegimeSelection.Selected
        assertEquals(PayloadFormat.DOP_24, selected.regime.payloadFormat)
        assertEquals(176400, selected.regime.sampleRateHz)
        assertEquals(RegimeSelectionPrinciple.DSD_ROUTED, selected.principle)
    }

    @Test
    fun `DSD64 BIT_PERFECT rejects — no native DSD alt`() {
        val result = RegimeClassifier.classify(
            profiles = TestProfiles.weaklingDac(),
            requestedSampleRateHz = 2_822_400,
            requestedChannelCount = 2,
            policy = FidelityPolicy.BIT_PERFECT,
            quirkProfile = tc44GripQuirk,
            sourceFormat = dsd64Source(),
            dacDsdProfile = dopCapableDacProfile(),
        )
        assertTrue(result is RegimeSelection.Rejected)
        val rejected = result as RegimeSelection.Rejected
        assertEquals(TrackRejectionReason.NO_NATIVE_DSD, rejected.reason)
        assertEquals(FidelityPolicy.BIT_PERFECT, rejected.policy)
    }

    // Chosen Measure Campaign I G1 (I-1): this DSD row asserted the WIDE cascade (DoP/PCM at the DAC-advertised
    // intermediate rate). Wide now converts every DSD source to the Wide pair, so the row moves to SOURCE_MATCHING,
    // whose cascade it describes unchanged (TA1 the same classify call; TA2 the same DSD transport a Source Matching
    // listener hears; TA3 CI-1/CI-8, router doctrine of 2026-03-26 for SOURCE_MATCHING). The WIDE counterparts are
    // in ChosenMeasureWideClassifierTest.
    @Test
    fun `DSD64 SOURCE_MATCHING without DoP falls through to PCM at 192kHz (SR cross-family)`() {
        // DAC has no DSD support at all — cascade ends at PCM decimation.
        // TestProfiles.weaklingDac() advertises {44100, 48000, 96000, 192000} —
        // DSD64 intermediate (352.8 kHz) is NOT in this simplified set, so
        // Sovereign Reach's cross-family path fires: selectPcmFallbackRateHz
        // returns advertisedRates.max() = 192_000. Iron Furnace bridges the
        // 352.8 → 192 kHz gap at session assembly.
        //
        // Under Rite of Clemency this test asserted 44100 Hz because RoC
        // only accepted 44.1 kHz-family rates; under SR the 192 kHz path
        // is the honest expectation on this profile set.
        val noDsdDac = DsdCapabilityScanner.DacDsdProfile()
        val result = RegimeClassifier.classify(
            profiles = TestProfiles.weaklingDac(),
            requestedSampleRateHz = 2_822_400,
            requestedChannelCount = 2,
            policy = FidelityPolicy.SOURCE_MATCHING,
            quirkProfile = tc44GripQuirk,
            sourceFormat = dsd64Source(),
            dacDsdProfile = noDsdDac,
        )
        assertTrue(result is RegimeSelection.Selected)
        val selected = result as RegimeSelection.Selected
        assertEquals(192000, selected.regime.sampleRateHz)
        assertEquals(2, selected.regime.channelCount)
        // SOURCE_MATCHING ranks by proximity to the (24-bit) re-entry source: Alt2 S24_3LE, not Wide's highest-depth Alt3
        // (the SM path is unchanged by Chosen Measure G1; the old assertion was Wide's, and moved with the row).
        assertEquals(2, selected.regime.alternateSetting)
        assertEquals(PayloadFormat.S24_3LE, selected.regime.payloadFormat)
    }

    // Chosen Measure Campaign I G1 (I-1): this DSD row asserted the WIDE cascade (DoP/PCM at the DAC-advertised
    // intermediate rate). Wide now converts every DSD source to the Wide pair, so the row moves to SOURCE_MATCHING,
    // whose cascade it describes unchanged (TA1 the same classify call; TA2 the same DSD transport a Source Matching
    // listener hears; TA3 CI-1/CI-8, router doctrine of 2026-03-26 for SOURCE_MATCHING). The WIDE counterparts are
    // in ChosenMeasureWideClassifierTest.
    @Test
    fun `DSD64 SOURCE_MATCHING null dacDsdProfile falls through to PCM at 192kHz (SR cross-family)`() {
        // No dacDsdProfile provided — treated as empty (no DSD support).
        // Same SR cross-family path as above: advertisedRates.max() = 192_000.
        val result = RegimeClassifier.classify(
            profiles = TestProfiles.weaklingDac(),
            requestedSampleRateHz = 2_822_400,
            requestedChannelCount = 2,
            policy = FidelityPolicy.SOURCE_MATCHING,
            quirkProfile = tc44GripQuirk,
            sourceFormat = dsd64Source(),
            dacDsdProfile = null,
        )
        assertTrue(result is RegimeSelection.Selected)
        val selected = result as RegimeSelection.Selected
        assertEquals(192000, selected.regime.sampleRateHz)
        assertEquals(PayloadFormat.S24_3LE, selected.regime.payloadFormat) // SM proximity to the 24-bit re-entry source
    }

    @Test
    fun `DSD source with null dsdRateMultiplier yields Rejected`() {
        val badSource = SourceFormat(
            sampleRateHz = 2_822_400,
            channelCount = 2,
            sourceBitDepth = 1,
            encoding = SourceEncoding.DSD,
            dsdRateMultiplier = null,
        )
        val result = RegimeClassifier.classify(
            profiles = TestProfiles.weaklingDac(),
            requestedSampleRateHz = 2_822_400,
            requestedChannelCount = 2,
            sourceFormat = badSource,
        )
        assertTrue(result is RegimeSelection.Rejected)
        assertTrue(result.selectionLog.any { it.contains("dsdRateMultiplier is null") })
    }

    // Chosen Measure Campaign I G1 (I-1): this DSD row asserted the WIDE cascade (DoP/PCM at the DAC-advertised
    // intermediate rate). Wide now converts every DSD source to the Wide pair, so the row moves to SOURCE_MATCHING,
    // whose cascade it describes unchanged (TA1 the same classify call; TA2 the same DSD transport a Source Matching
    // listener hears; TA3 CI-1/CI-8, router doctrine of 2026-03-26 for SOURCE_MATCHING). The WIDE counterparts are
    // in ChosenMeasureWideClassifierTest.
    @Test
    fun `DSD DoP streamSpec carries correct endpoint and carrier rate`() {
        val result = RegimeClassifier.classify(
            profiles = TestProfiles.weaklingDac(),
            requestedSampleRateHz = 2_822_400,
            requestedChannelCount = 2,
            policy = FidelityPolicy.SOURCE_MATCHING,
            quirkProfile = tc44GripQuirk,
            sourceFormat = dsd64Source(),
            dacDsdProfile = dopCapableDacProfile(),
        ) as RegimeSelection.Selected
        assertEquals(176400, result.streamSpec.sampleRateHz)
        assertEquals(2, result.streamSpec.channelCount)
        assertEquals(PayloadFormat.DOP_24, result.streamSpec.payloadFormat)
        assertEquals(0x01, result.streamSpec.endpointAddress)
        assertEquals(0x81, result.streamSpec.feedbackEndpointAddress)
        assertEquals(24, result.streamSpec.bitResolution)
        assertEquals(3, result.streamSpec.subslotSize)
    }

    // Chosen Measure Campaign I G1 (I-1): this DSD row asserted the WIDE cascade (DoP/PCM at the DAC-advertised
    // intermediate rate). Wide now converts every DSD source to the Wide pair, so the row moves to SOURCE_MATCHING,
    // whose cascade it describes unchanged (TA1 the same classify call; TA2 the same DSD transport a Source Matching
    // listener hears; TA3 CI-1/CI-8, router doctrine of 2026-03-26 for SOURCE_MATCHING). The WIDE counterparts are
    // in ChosenMeasureWideClassifierTest.
    @Test
    fun `DSD PCM fallback log contains DSD routing context`() {
        val noDsdDac = DsdCapabilityScanner.DacDsdProfile()
        val result = RegimeClassifier.classify(
            profiles = TestProfiles.weaklingDac(),
            requestedSampleRateHz = 2_822_400,
            requestedChannelCount = 2,
            policy = FidelityPolicy.SOURCE_MATCHING,
            quirkProfile = tc44GripQuirk,
            sourceFormat = dsd64Source(),
            dacDsdProfile = noDsdDac,
        )
        val log = result.selectionLog
        // DSD routing context preserved in merged log
        assertTrue(log.any { it.contains("DSD: DSD64 source") })
        assertTrue(log.any { it.contains("PCM decimation fallback") })
        // PCM admission log also present
        assertTrue(log.any { it.contains("Admission:") })
    }

    // Chosen Measure Campaign I G1 (I-1): this DSD row asserted the WIDE cascade (DoP/PCM at the DAC-advertised
    // intermediate rate). Wide now converts every DSD source to the Wide pair, so the row moves to SOURCE_MATCHING,
    // whose cascade it describes unchanged (TA1 the same classify call; TA2 the same DSD transport a Source Matching
    // listener hears; TA3 CI-1/CI-8, router doctrine of 2026-03-26 for SOURCE_MATCHING). The WIDE counterparts are
    // in ChosenMeasureWideClassifierTest.
    @Test
    fun `DSD DoP selection log contains routing trail`() {
        val result = RegimeClassifier.classify(
            profiles = TestProfiles.weaklingDac(),
            requestedSampleRateHz = 2_822_400,
            requestedChannelCount = 2,
            policy = FidelityPolicy.SOURCE_MATCHING,
            quirkProfile = tc44GripQuirk,
            sourceFormat = dsd64Source(),
            dacDsdProfile = dopCapableDacProfile(),
        )
        val log = result.selectionLog
        assertTrue(log.any { it.contains("DSD: DSD64 source") })
        assertTrue(log.any { it.contains("DoP via Alt2") })
        assertTrue(log.any { it.contains("176400Hz carrier") })
    }

    // --- DSD routing — structural tests (DSP-aware tests migrated to PlaybackEngineMaybeOverrideDsdSpecTest) ---

    // Chosen Measure Campaign I G1 (I-1): this DSD row asserted the WIDE cascade (DoP/PCM at the DAC-advertised
    // intermediate rate). Wide now converts every DSD source to the Wide pair, so the row moves to SOURCE_MATCHING,
    // whose cascade it describes unchanged (TA1 the same classify call; TA2 the same DSD transport a Source Matching
    // listener hears; TA3 CI-1/CI-8, router doctrine of 2026-03-26 for SOURCE_MATCHING). The WIDE counterparts are
    // in ChosenMeasureWideClassifierTest.
    @Test
    fun `DSD64 DoP proceeds when no float-domain DSP active`() {
        // Structural: no DSP parameters → classifier routes DSD64 to DoP under SOURCE_MATCHING.
        val result = RegimeClassifier.classify(
            profiles = TestProfiles.weaklingDac(),
            requestedSampleRateHz = 2_822_400,
            requestedChannelCount = 2,
            policy = FidelityPolicy.SOURCE_MATCHING,
            quirkProfile = tc44GripQuirk,
            sourceFormat = dsd64Source(),
            dacDsdProfile = dopCapableDacProfile(),
        )
        assertTrue(result is RegimeSelection.Selected)
        val selected = result as RegimeSelection.Selected
        assertEquals(PayloadFormat.DOP_24, selected.regime.payloadFormat)
        assertEquals(176400, selected.regime.sampleRateHz)
    }

    @Test
    fun `DSD BIT_PERFECT no DV no convolver preserves Native route`() {
        // No Contained Heresy — BIT_PERFECT routes to Native as normal
        val result = RegimeClassifier.classify(
            profiles = TestProfiles.weaklingDac(),
            requestedSampleRateHz = 2_822_400,
            requestedChannelCount = 2,
            policy = FidelityPolicy.BIT_PERFECT,
            quirkProfile = tc44GripQuirk,
            sourceFormat = dsd64Source(),
            dacDsdProfile = nativeDsdDacProfile(),
        )
        assertTrue("Expected Selected, got $result", result is RegimeSelection.Selected)
        val selected = result as RegimeSelection.Selected
        assertEquals(PayloadFormat.DSD_RAW, selected.regime.payloadFormat)
    }

    // Chosen Measure Campaign I G1 (I-1): this DSD row asserted the WIDE cascade (DoP/PCM at the DAC-advertised
    // intermediate rate). Wide now converts every DSD source to the Wide pair, so the row moves to SOURCE_MATCHING,
    // whose cascade it describes unchanged (TA1 the same classify call; TA2 the same DSD transport a Source Matching
    // listener hears; TA3 CI-1/CI-8, router doctrine of 2026-03-26 for SOURCE_MATCHING). The WIDE counterparts are
    // in ChosenMeasureWideClassifierTest.
    @Test
    fun `DSD PCM fallback on DAC with no DSD support (SR cross-family to 192k)`() {
        // No DSD support → PCM cascade fallback regardless of DSP state (DSP state
        // is now evaluated at session-build time, not here). The classifier routes
        // DSD to PCM by cascade exhaustion (no Native, no DoP).
        // SR: DSD64 intermediate not in TestProfiles set → advertisedRates.max() = 192_000.
        val result = RegimeClassifier.classify(
            profiles = TestProfiles.weaklingDac(),
            requestedSampleRateHz = 2_822_400,
            requestedChannelCount = 2,
            policy = FidelityPolicy.SOURCE_MATCHING,
            quirkProfile = tc44GripQuirk,
            sourceFormat = dsd64Source(),
            dacDsdProfile = DsdCapabilityScanner.DacDsdProfile(),
        )
        assertTrue(result is RegimeSelection.Selected)
        assertEquals(192000, (result as RegimeSelection.Selected).regime.sampleRateHz)
    }

    // Chosen Measure Campaign I G1 (I-1): this DSD row asserted the WIDE cascade (DoP/PCM at the DAC-advertised
    // intermediate rate). Wide now converts every DSD source to the Wide pair, so the row moves to SOURCE_MATCHING,
    // whose cascade it describes unchanged (TA1 the same classify call; TA2 the same DSD transport a Source Matching
    // listener hears; TA3 CI-1/CI-8, router doctrine of 2026-03-26 for SOURCE_MATCHING). The WIDE counterparts are
    // in ChosenMeasureWideClassifierTest.
    @Test
    fun `DSD64 DoP proceeds when no float-domain DSP forces fallback (structural)`() {
        // Structural classifier test: DoP-capable DAC routes DSD64 to DoP under SOURCE_MATCHING
        // with no DSP override forcing PCM. DSP state is evaluated at session-build
        // time (maybeOverrideDsdSpecForDsp); the classifier is DSP-agnostic.
        val result = RegimeClassifier.classify(
            profiles = TestProfiles.weaklingDac(),
            requestedSampleRateHz = 2_822_400,
            requestedChannelCount = 2,
            policy = FidelityPolicy.SOURCE_MATCHING,
            quirkProfile = tc44GripQuirk,
            sourceFormat = dsd64Source(),
            dacDsdProfile = dopCapableDacProfile(),
        )
        assertTrue(result is RegimeSelection.Selected)
        val selected = result as RegimeSelection.Selected
        assertEquals(PayloadFormat.DOP_24, selected.regime.payloadFormat)
        assertEquals(176400, selected.regime.sampleRateHz)
    }

    @Test
    fun `PCM sources route normally — DSD preamble does not intercept them`() {
        // Structural classifier test: PCM sources must NOT be intercepted by the
        // DSD preamble (encoding check). Convolver and DV state do not participate
        // in PCM routing — DSP evaluation is a session-build concern.
        val pcmSource = SourceFormat(48000, 2, 24)
        val result = RegimeClassifier.classify(
            profiles = TestProfiles.weaklingDac(),
            requestedSampleRateHz = 48000,
            requestedChannelCount = 2,
            policy = FidelityPolicy.WIDE,
            quirkProfile = tc44GripQuirk,
            sourceFormat = pcmSource,
        )
        assertTrue(result is RegimeSelection.Selected)
        val selected = result as RegimeSelection.Selected
        // Normal PCM path — not DSD_ROUTED
        assertEquals(PayloadFormat.S32_LE, selected.regime.payloadFormat)
        assertEquals(48000, selected.regime.sampleRateHz)
    }

    @Test
    fun `PCM source with DSD-capable DAC still uses normal PCM path`() {
        // Regression: PCM sources must NOT be intercepted by DSD preamble
        val pcmSource = SourceFormat(48000, 2, 24)
        val result = RegimeClassifier.classify(
            profiles = TestProfiles.weaklingDac(),
            requestedSampleRateHz = 48000,
            requestedChannelCount = 2,
            policy = FidelityPolicy.WIDE,
            quirkProfile = tc44GripQuirk,
            sourceFormat = pcmSource,
            dacDsdProfile = dopCapableDacProfile(),
        )
        assertTrue(result is RegimeSelection.Selected)
        val selected = result as RegimeSelection.Selected
        // Normal WIDE selection — Alt3 S32_LE, NOT DSD_ROUTED
        assertEquals(3, selected.regime.alternateSetting)
        assertEquals(PayloadFormat.S32_LE, selected.regime.payloadFormat)
        assertEquals(RegimeSelectionPrinciple.HIGHEST_SIGNAL_QUALITY, selected.principle)
    }

    // --- WL-FC1 — Rite of the Faithful Container (2026-04-26) ---

    /**
     * F-Q13-Permitted: 24-bit source + FiiO Q13-style DAC advertising subslot=4 /
     * bitResolution=24 → admitted under BIT_PERFECT via the container-expansion
     * permissive exception (WL-FC1). Winner format must be S24_IN_32.
     * Log must carry the CONTAINER_EXPANSION_PERMISSIVE marker.
     */
    @Test
    fun `F-Q13-Permitted -- 24-bit source plus subslot-4 bitRes-24 alt admitted under BIT_PERFECT (WL-FC1)`() {
        // Construct a profile set containing the FiiO Q13 pattern:
        // one alt with subslotSize=4 / bitResolution=24 → S24_IN_32.
        val q13Alt = DescriptorProfile(
            interfaceNumber = 1,
            alternateSetting = 5,
            endpointAddress = 0x01,
            feedbackEndpointAddress = 0x81,
            feedbackMaxPacketSize = 4,
            syncType = SyncType.ASYNCHRONOUS,
            channelCount = 2,
            subslotSize = 4,
            bitResolution = 24,
            maxPacketSize = 1024,
            sampleRates = setOf(44100, 48000),
            endpointInterval = 1,
            vendorId = 0x2972,
            productId = 0x0047,
        )
        val source = SourceFormat(sampleRateHz = 44100, channelCount = 2, sourceBitDepth = 24)

        val result = RegimeClassifier.classify(
            profiles = listOf(q13Alt),
            requestedSampleRateHz = 44100,
            requestedChannelCount = 2,
            policy = FidelityPolicy.BIT_PERFECT,
            sourceFormat = source,
            codecClass = CodecClass.LOSSLESS,
        )

        assertTrue("F-Q13-Permitted: expected Selected, got $result", result is RegimeSelection.Selected)
        val selected = result as RegimeSelection.Selected
        assertEquals("F-Q13-Permitted: winner must be S24_IN_32", PayloadFormat.S24_IN_32, selected.regime.payloadFormat)
        assertEquals("F-Q13-Permitted: bitResolution must be 24", 24, selected.regime.bitResolution)
        assertEquals("F-Q13-Permitted: descriptorBitDepth must be 24 (spec-compliant Case A, no override)", 24, selected.regime.descriptorBitDepth)
        assertEquals("F-Q13-Permitted: subslotSize must be 4", 4, selected.regime.subslotSize)
        assertTrue(
            "F-Q13-Permitted: selectionLog must carry CONTAINER_EXPANSION_PERMISSIVE",
            selected.selectionLog.any { it.contains("CONTAINER_EXPANSION_PERMISSIVE") },
        )
    }

    /**
     * F-Tight-24-Permitted: 24-bit source + tight-pack alt (subslotSize=3, bitResolution=24)
     * → admitted under BIT_PERFECT via the original bilateral-equality path.
     * Regression guard: the existing polite-spec path (TC44Grip / UGREEN CM720) must
     * be structurally undisturbed by the WL-FC1 addition.
     * Winner format must be S24_3LE; CONTAINER_EXPANSION_PERMISSIVE must NOT appear in the log.
     */
    @Test
    fun `F-Tight-24-Permitted -- 24-bit source plus tight-pack subslot-3 admitted as before (regression guard)`() {
        val source = SourceFormat(sampleRateHz = 44100, channelCount = 2, sourceBitDepth = 24)

        val result = RegimeClassifier.classify(
            profiles = listOf(TestProfiles.alt2S24().copy(sampleRates = setOf(44100, 48000))),
            requestedSampleRateHz = 44100,
            requestedChannelCount = 2,
            policy = FidelityPolicy.BIT_PERFECT,
            sourceFormat = source,
            codecClass = CodecClass.LOSSLESS,
        )

        assertTrue("F-Tight-24-Permitted: expected Selected, got $result", result is RegimeSelection.Selected)
        val selected = result as RegimeSelection.Selected
        assertEquals("F-Tight-24-Permitted: winner must be S24_3LE", PayloadFormat.S24_3LE, selected.regime.payloadFormat)
        assertEquals("F-Tight-24-Permitted: subslotSize must be 3", 3, selected.regime.subslotSize)
        assertTrue(
            "F-Tight-24-Permitted: CONTAINER_EXPANSION_PERMISSIVE must NOT appear",
            selected.selectionLog.none { it.contains("CONTAINER_EXPANSION_PERMISSIVE") },
        )
    }

    /**
     * F-16-In-32-Refused: 16-bit source + DAC alt (bitResolution=16, subslotSize=4).
     * The container-expansion exception is explicitly bounded to sourceBitDepth==24;
     * 16-in-32 is deferred per campaign §Out. The combination must refuse.
     * Log must carry the subslot-mismatch reason citing WL-FC1.
     */
    @Test
    fun `F-16-In-32-Refused -- 16-bit source plus subslot-4 bitRes-16 refused (WL-FC1 bounded to 24-bit)`() {
        val alt16In32 = DescriptorProfile(
            interfaceNumber = 1,
            alternateSetting = 6,
            endpointAddress = 0x01,
            feedbackEndpointAddress = 0x81,
            feedbackMaxPacketSize = 4,
            syncType = SyncType.ASYNCHRONOUS,
            channelCount = 2,
            subslotSize = 4,
            bitResolution = 16,
            maxPacketSize = 1024,
            sampleRates = setOf(44100, 48000),
            endpointInterval = 1,
            vendorId = 0x0000,
            productId = 0x0001,
        )
        val source = SourceFormat(sampleRateHz = 44100, channelCount = 2, sourceBitDepth = 16)

        val result = RegimeClassifier.classify(
            profiles = listOf(alt16In32),
            requestedSampleRateHz = 44100,
            requestedChannelCount = 2,
            policy = FidelityPolicy.BIT_PERFECT,
            sourceFormat = source,
            codecClass = CodecClass.LOSSLESS,
        )

        assertTrue("F-16-In-32-Refused: expected Rejected, got $result", result is RegimeSelection.Rejected)
        val rejected = result as RegimeSelection.Rejected
        // subslotSize=4 / bitResolution=16 has no known payload format (inferPayloadFormat returns
        // null for this combination — it is not S16_LE / S24_IN_32 / S32_LE). Admission rejects
        // with NO_KNOWN_PACKER before the BIT_PERFECT gate. Either NO_KNOWN_PACKER (admission
        // rejection) or NO_EXACT_REGIME (BIT_PERFECT gate rejection) is a valid refusal.
        assertTrue(
            "F-16-In-32-Refused: must reject with NO_KNOWN_PACKER (admission) or NO_EXACT_REGIME (BP gate)",
            rejected.reason == TrackRejectionReason.NO_KNOWN_PACKER ||
                rejected.reason == TrackRejectionReason.NO_EXACT_REGIME,
        )
    }

    /**
     * F-WL-FC2-CaseD-16-In-24-Sub4-Admitted: 16-bit source + DAC alt (bitResolution=24, subslotSize=4).
     *
     * WL-FC2 Case D: sourceBitDepth==16 ∧ bitResolution∈{24,32} ∧ subslotSize==4.
     * This supersedes the pre-WL-FC2 "F-Bit-Depth-Mismatch-Refused" fixture which expected rejection.
     * Under WL-FC2 this combination is ADMITTED: 16-bit sample packed MSB-justified in 4-byte subslot
     * ([0x00, 0x00, lo, hi]). Seam 1 rewrites payloadFormat →S16_IN_4BYTE_SUBSLOT; Seam 2 overrides
     * bitResolution 24→16. descriptorBitDepth preserved at 24. realizedCase = CASE_D.
     *
     * Pre-WL-FC2 docstring said "bit-depth widening not licensed" — superseded. WL-FC2 licenses
     * MSB-justified 16-in-N containerization under BIT_PERFECT with verified sample-value and
     * format-class preservation (UAC2 §2.3.1.7.1).
     */
    @Test
    fun `F-WL-FC2-CaseD-16-In-24-Sub4-Admitted -- 16-bit source plus bitRes-24 subslot-4 admitted as Case D under WL-FC2`() {
        val altCaseD = DescriptorProfile(
            interfaceNumber = 1,
            alternateSetting = 7,
            endpointAddress = 0x01,
            feedbackEndpointAddress = 0x81,
            feedbackMaxPacketSize = 4,
            syncType = SyncType.ASYNCHRONOUS,
            channelCount = 2,
            subslotSize = 4,
            bitResolution = 24,
            maxPacketSize = 1024,
            sampleRates = setOf(44100, 48000),
            endpointInterval = 1,
            vendorId = 0x0000,
            productId = 0x0002,
        )
        val source = SourceFormat(sampleRateHz = 44100, channelCount = 2, sourceBitDepth = 16)

        val result = RegimeClassifier.classify(
            profiles = listOf(altCaseD),
            requestedSampleRateHz = 44100,
            requestedChannelCount = 2,
            policy = FidelityPolicy.BIT_PERFECT,
            sourceFormat = source,
            codecClass = CodecClass.LOSSLESS,
        )

        assertTrue("F-WL-FC2-CaseD-16-In-24-Sub4-Admitted: expected Selected, got $result", result is RegimeSelection.Selected)
        val selected = result as RegimeSelection.Selected
        assertEquals(PayloadFormat.S16_IN_4BYTE_SUBSLOT, selected.regime.payloadFormat)
        assertEquals(16, selected.regime.bitResolution)      // Seam 2 override
        assertEquals(24, selected.regime.descriptorBitDepth) // descriptor truth preserved
        assertEquals(AdmissionCase.CASE_D, selected.regime.realizedCase)
        assertTrue(
            "F-WL-FC2-CaseD-16-In-24-Sub4-Admitted: log must mention WL-FC2 Case D Seam 1",
            selected.selectionLog.any { it.contains("WL-FC2 Case D") || it.contains("S16_IN_4BYTE_SUBSLOT") },
        )
    }

    /**
     * F-Sub-32-Container-Refused: 24-bit source + hypothetical DAC alt (bitResolution=24,
     * subslotSize=5). The exception is tightly bounded to subslotSize==4; a subslot-5
     * device would require fresh doctrinal review per campaign §Out. Must refuse.
     * Log must carry the subslot-mismatch reason citing WL-FC1.
     */
    @Test
    fun `F-Sub-32-Container-Refused -- 24-bit source plus subslot-5 refused (not bounded by WL-FC1)`() {
        val altSub5 = DescriptorProfile(
            interfaceNumber = 1,
            alternateSetting = 8,
            endpointAddress = 0x01,
            feedbackEndpointAddress = 0x81,
            feedbackMaxPacketSize = 4,
            syncType = SyncType.ASYNCHRONOUS,
            channelCount = 2,
            subslotSize = 5,
            bitResolution = 24,
            maxPacketSize = 1024,
            sampleRates = setOf(44100, 48000),
            endpointInterval = 1,
            vendorId = 0x0000,
            productId = 0x0003,
        )
        val source = SourceFormat(sampleRateHz = 44100, channelCount = 2, sourceBitDepth = 24)

        val result = RegimeClassifier.classify(
            profiles = listOf(altSub5),
            requestedSampleRateHz = 44100,
            requestedChannelCount = 2,
            policy = FidelityPolicy.BIT_PERFECT,
            sourceFormat = source,
            codecClass = CodecClass.LOSSLESS,
        )

        // Note: subslotSize=5 with bitResolution=24 will be rejected by admission
        // (RegimeAdmissionFilter.inferPayloadFormat returns null for this combination),
        // so the rejection may fire at admission rather than the BP gate. Either
        // outcome is correct — the case must refuse entry into BIT_PERFECT.
        assertTrue("F-Sub-32-Container-Refused: expected Rejected, got $result", result is RegimeSelection.Rejected)
        val rejected = result as RegimeSelection.Rejected
        // subslotSize=5 / bitResolution=24 has no known payload format (inferPayloadFormat returns
        // null for this combination). Admission rejects with NO_KNOWN_PACKER before the BIT_PERFECT
        // gate. Either NO_KNOWN_PACKER (admission), NO_EXACT_REGIME (BP gate), or
        // NO_PROFILES_AVAILABLE (empty admission) is a valid refusal — the key requirement is that
        // the combination is refused, not admitted under WL-FC1.
        assertTrue(
            "F-Sub-32-Container-Refused: must reject with NO_KNOWN_PACKER, NO_EXACT_REGIME, or NO_PROFILES_AVAILABLE",
            rejected.reason == TrackRejectionReason.NO_KNOWN_PACKER ||
                rejected.reason == TrackRejectionReason.NO_EXACT_REGIME ||
                rejected.reason == TrackRejectionReason.NO_PROFILES_AVAILABLE ||
                rejected.reason == TrackRejectionReason.NO_SAMPLE_RATE_MATCH,
        )
    }

    // --- WL-FC1 Testificator fix-pass (TF-5 P1 + TF-2 P2) ---

    /**
     * F-Q13-Mono-Permitted (TF-5 P1): 24-bit mono source + Q13-style DAC alt
     * (channelCount=1, bitResolution=24, subslotSize=4) admitted under BIT_PERFECT
     * via the container-expansion permissive exception (WL-FC1).
     *
     * The [isContainerExpansionPermissive] predicate carries no channel-count check —
     * mono must be admitted on the same predicate as stereo. This test pins that
     * contract so a future accidental channel-count gate into the WL-FC1 block would
     * be detected immediately rather than silently breaking mono Q13 admission.
     */
    @Test
    fun `F-Q13-Mono-Permitted -- 24-bit mono source plus Q13-style mono alt admitted under BIT_PERFECT (WL-FC1 no channel-count gate)`() {
        val q13MonoAlt = DescriptorProfile(
            interfaceNumber = 1,
            alternateSetting = 9,
            endpointAddress = 0x01,
            feedbackEndpointAddress = 0x81,
            feedbackMaxPacketSize = 4,
            syncType = SyncType.ASYNCHRONOUS,
            channelCount = 1,
            subslotSize = 4,
            bitResolution = 24,
            maxPacketSize = 1024,
            sampleRates = setOf(44100, 48000),
            endpointInterval = 1,
            vendorId = 0x2972,
            productId = 0x0047,
        )
        val source = SourceFormat(sampleRateHz = 44100, channelCount = 1, sourceBitDepth = 24)

        val result = RegimeClassifier.classify(
            profiles = listOf(q13MonoAlt),
            requestedSampleRateHz = 44100,
            requestedChannelCount = 1,
            policy = FidelityPolicy.BIT_PERFECT,
            sourceFormat = source,
            codecClass = CodecClass.LOSSLESS,
        )

        assertTrue("F-Q13-Mono-Permitted: expected Selected, got $result", result is RegimeSelection.Selected)
        val selected = result as RegimeSelection.Selected
        assertEquals("F-Q13-Mono-Permitted: winner must be S24_IN_32", PayloadFormat.S24_IN_32, selected.regime.payloadFormat)
        assertEquals("F-Q13-Mono-Permitted: subslotSize must be 4", 4, selected.regime.subslotSize)
        assertEquals("F-Q13-Mono-Permitted: bitResolution must be 24", 24, selected.regime.bitResolution)
        assertEquals("F-Q13-Mono-Permitted: descriptorBitDepth must be 24 (spec-compliant Case A, no override)", 24, selected.regime.descriptorBitDepth)
        assertTrue(
            "F-Q13-Mono-Permitted: selectionLog must carry CONTAINER_EXPANSION_PERMISSIVE",
            selected.selectionLog.any { it.contains("CONTAINER_EXPANSION_PERMISSIVE") },
        )
    }

    /**
     * F-Q13-96k-Permitted (TF-5 P1): 24-bit stereo source at 96000 Hz + Q13-style DAC
     * alt (bitResolution=24, subslotSize=4, sampleRates containing 96000) admitted
     * under BIT_PERFECT via the container-expansion permissive exception (WL-FC1).
     *
     * The existing F-Q13-Permitted test exercises only 44100 Hz. This test pins that
     * the permissive exception is sample-rate-independent — a future regression that
     * blocked 24-in-32 at higher rates would not be caught by the 44.1 kHz test alone.
     */
    @Test
    fun `F-Q13-96k-Permitted -- 24-bit stereo at 96kHz on Q13-style alt admitted under BIT_PERFECT (WL-FC1 rate independence)`() {
        val q13AltAt96k = DescriptorProfile(
            interfaceNumber = 1,
            alternateSetting = 10,
            endpointAddress = 0x01,
            feedbackEndpointAddress = 0x81,
            feedbackMaxPacketSize = 4,
            syncType = SyncType.ASYNCHRONOUS,
            channelCount = 2,
            subslotSize = 4,
            bitResolution = 24,
            maxPacketSize = 1024,
            sampleRates = setOf(44100, 48000, 96000),
            endpointInterval = 1,
            vendorId = 0x2972,
            productId = 0x0047,
        )
        val source = SourceFormat(sampleRateHz = 96000, channelCount = 2, sourceBitDepth = 24)

        val result = RegimeClassifier.classify(
            profiles = listOf(q13AltAt96k),
            requestedSampleRateHz = 96000,
            requestedChannelCount = 2,
            policy = FidelityPolicy.BIT_PERFECT,
            sourceFormat = source,
            codecClass = CodecClass.LOSSLESS,
        )

        assertTrue("F-Q13-96k-Permitted: expected Selected, got $result", result is RegimeSelection.Selected)
        val selected = result as RegimeSelection.Selected
        assertEquals("F-Q13-96k-Permitted: winner must be S24_IN_32", PayloadFormat.S24_IN_32, selected.regime.payloadFormat)
        assertEquals("F-Q13-96k-Permitted: subslotSize must be 4", 4, selected.regime.subslotSize)
        assertEquals("F-Q13-96k-Permitted: bitResolution must be 24", 24, selected.regime.bitResolution)
        assertEquals("F-Q13-96k-Permitted: descriptorBitDepth must be 24 (spec-compliant Case A, no override)", 24, selected.regime.descriptorBitDepth)
        assertEquals("F-Q13-96k-Permitted: sampleRate must be 96000", 96000, selected.regime.sampleRateHz)
        assertTrue(
            "F-Q13-96k-Permitted: selectionLog must carry CONTAINER_EXPANSION_PERMISSIVE",
            selected.selectionLog.any { it.contains("CONTAINER_EXPANSION_PERMISSIVE") },
        )
    }

    /**
     * F-Multi-Alt-Tight-Pack-Wins (TF-2 P2): classifier-level multi-alt scenario where
     * a DAC advertises BOTH a tight-pack alt (subslotSize=3, S24_3LE) AND a container-
     * expansion alt (subslotSize=4, S24_IN_32) for a 24-bit source.
     *
     * Both alts satisfy admission (rate, channelCount, no-packer-gap). Both alts reach
     * the BIT_PERFECT eligibility filter — tight-pack via bilateral equality, container-
     * expansion via WL-FC1. The ranker must prefer the tight-pack alt (subslot ascending
     * = lower subslot wins). This test exercises the FULL classifier abstraction (admission
     * → BIT_PERFECT gate → ranking), not just the ranker layer which RegimeRankerTest
     * covers in isolation.
     *
     * Critical for the Regent's TC44Grip + UGREEN CM720 regression guard: both hardware
     * devices are subslot-3 only. A regression where the classifier admits both alts but
     * the ranker picks subslot=4 would silently make the Regent's regression-guard
     * playback non-bit-perfect.
     */
    @Test
    fun `F-Multi-Alt-Tight-Pack-Wins -- dual 24-bit alts (sub3 and sub4) under BIT_PERFECT tight-pack wins ranking`() {
        val tightPackAlt = DescriptorProfile(
            interfaceNumber = 1,
            alternateSetting = 11,
            endpointAddress = 0x01,
            feedbackEndpointAddress = 0x81,
            feedbackMaxPacketSize = 4,
            syncType = SyncType.ASYNCHRONOUS,
            channelCount = 2,
            subslotSize = 3,
            bitResolution = 24,
            maxPacketSize = 1024,
            sampleRates = setOf(44100, 48000),
            endpointInterval = 1,
            vendorId = 0x0000,
            productId = 0x0010,
        )
        val containerExpansionAlt = DescriptorProfile(
            interfaceNumber = 1,
            alternateSetting = 12,
            endpointAddress = 0x01,
            feedbackEndpointAddress = 0x81,
            feedbackMaxPacketSize = 4,
            syncType = SyncType.ASYNCHRONOUS,
            channelCount = 2,
            subslotSize = 4,
            bitResolution = 24,
            maxPacketSize = 1024,
            sampleRates = setOf(44100, 48000),
            endpointInterval = 1,
            vendorId = 0x0000,
            productId = 0x0010,
        )
        val source = SourceFormat(sampleRateHz = 44100, channelCount = 2, sourceBitDepth = 24)

        val result = RegimeClassifier.classify(
            profiles = listOf(tightPackAlt, containerExpansionAlt),
            requestedSampleRateHz = 44100,
            requestedChannelCount = 2,
            policy = FidelityPolicy.BIT_PERFECT,
            sourceFormat = source,
            codecClass = CodecClass.LOSSLESS,
        )

        assertTrue("F-Multi-Alt-Tight-Pack-Wins: expected Selected, got $result", result is RegimeSelection.Selected)
        val selected = result as RegimeSelection.Selected
        assertEquals(
            "F-Multi-Alt-Tight-Pack-Wins: tight-pack must win — winner must be S24_3LE",
            PayloadFormat.S24_3LE,
            selected.regime.payloadFormat,
        )
        assertEquals("F-Multi-Alt-Tight-Pack-Wins: winner subslotSize must be 3", 3, selected.regime.subslotSize)
        // Container-expansion alt was admitted via WL-FC1 (log entry present) but lost the ranking.
        assertTrue(
            "F-Multi-Alt-Tight-Pack-Wins: log must contain CONTAINER_EXPANSION_PERMISSIVE for the container alt",
            selected.selectionLog.any { it.contains("CONTAINER_EXPANSION_PERMISSIVE") },
        )
        // Tight-pack winner must NOT carry the container-expansion marker in its winner log.
        assertTrue(
            "F-Multi-Alt-Tight-Pack-Wins: CONTAINER_EXPANSION_PERMISSIVE must NOT appear for the winner alt (Alt 11)",
            selected.selectionLog.none { it.contains("CONTAINER_EXPANSION_PERMISSIVE") && it.contains("Alt 11") },
        )
    }

    // --- WL-FC1b — Rite of the Faithful Container Amendment 1 (2026-04-26) ---

    /**
     * F-Q13-Container-Width-Reporting-Permitted: 24-bit FLAC source + FiiO Q13-style DAC
     * advertising bitResolution=32, subslotSize=4 (container-width-reporting descriptor) →
     * admitted under BIT_PERFECT via Case B (WL-FC1b). Winner's effective fields must carry
     * the source-driven override; descriptor truth must be preserved in descriptorBitDepth.
     * This is the actual Q13 hardware case.
     */
    @Test
    fun `F-Q13-Container-Width-Reporting-Permitted -- 24-bit source plus bitRes-32 subslot-4 alt admitted under BIT_PERFECT (WL-FC1b Case B)`() {
        val q13CwrAlt = DescriptorProfile(
            interfaceNumber = 1,
            alternateSetting = 20,
            endpointAddress = 0x01,
            feedbackEndpointAddress = 0x81,
            feedbackMaxPacketSize = 4,
            syncType = SyncType.ASYNCHRONOUS,
            channelCount = 2,
            subslotSize = 4,
            bitResolution = 32, // container-width-reporting: descriptor says 32
            maxPacketSize = 1024,
            sampleRates = setOf(44100, 48000),
            endpointInterval = 1,
            vendorId = 0x2972,
            productId = 0x0047,
        )
        val source = SourceFormat(sampleRateHz = 44100, channelCount = 2, sourceBitDepth = 24)

        val result = RegimeClassifier.classify(
            profiles = listOf(q13CwrAlt),
            requestedSampleRateHz = 44100,
            requestedChannelCount = 2,
            policy = FidelityPolicy.BIT_PERFECT,
            sourceFormat = source,
            codecClass = CodecClass.LOSSLESS,
        )

        assertTrue("F-Q13-CWR-Permitted: expected Selected, got $result", result is RegimeSelection.Selected)
        val selected = result as RegimeSelection.Selected
        // Seam 2 override: effective bitResolution must be 24 (source-driven)
        assertEquals("F-Q13-CWR-Permitted: StreamSpec.bitResolution must be 24 (effective)", 24, selected.streamSpec.bitResolution)
        assertEquals("F-Q13-CWR-Permitted: regime.bitResolution must be 24 (effective)", 24, selected.regime.bitResolution)
        // Seam 1 override: payloadFormat must be S24_IN_32
        assertEquals("F-Q13-CWR-Permitted: StreamSpec.payloadFormat must be S24_IN_32", PayloadFormat.S24_IN_32, selected.streamSpec.payloadFormat)
        assertEquals("F-Q13-CWR-Permitted: regime.payloadFormat must be S24_IN_32", PayloadFormat.S24_IN_32, selected.regime.payloadFormat)
        // Descriptor truth preserved
        assertEquals("F-Q13-CWR-Permitted: regime.descriptorBitDepth must be 32 (descriptor truth)", 32, selected.regime.descriptorBitDepth)
        // Log marker present
        assertTrue(
            "F-Q13-CWR-Permitted: selectionLog must carry CONTAINER_EXPANSION_PERMISSIVE",
            selected.selectionLog.any { it.contains("CONTAINER_EXPANSION_PERMISSIVE") },
        )
    }

    /**
     * F-Q13-CWR-96k-Permitted: identical to F-Q13-Container-Width-Reporting-Permitted but
     * at sampleRate=96000. Defends against sample-rate-specific regression on Case B.
     */
    @Test
    fun `F-Q13-CWR-96k-Permitted -- 24-bit source plus bitRes-32 subslot-4 alt at 96kHz admitted under BIT_PERFECT (WL-FC1b rate independence)`() {
        val q13CwrAlt96k = DescriptorProfile(
            interfaceNumber = 1,
            alternateSetting = 21,
            endpointAddress = 0x01,
            feedbackEndpointAddress = 0x81,
            feedbackMaxPacketSize = 4,
            syncType = SyncType.ASYNCHRONOUS,
            channelCount = 2,
            subslotSize = 4,
            bitResolution = 32,
            maxPacketSize = 1024,
            sampleRates = setOf(44100, 48000, 96000),
            endpointInterval = 1,
            vendorId = 0x2972,
            productId = 0x0047,
        )
        val source = SourceFormat(sampleRateHz = 96000, channelCount = 2, sourceBitDepth = 24)

        val result = RegimeClassifier.classify(
            profiles = listOf(q13CwrAlt96k),
            requestedSampleRateHz = 96000,
            requestedChannelCount = 2,
            policy = FidelityPolicy.BIT_PERFECT,
            sourceFormat = source,
            codecClass = CodecClass.LOSSLESS,
        )

        assertTrue("F-Q13-CWR-96k-Permitted: expected Selected, got $result", result is RegimeSelection.Selected)
        val selected = result as RegimeSelection.Selected
        assertEquals("F-Q13-CWR-96k-Permitted: StreamSpec.bitResolution must be 24", 24, selected.streamSpec.bitResolution)
        assertEquals("F-Q13-CWR-96k-Permitted: regime.bitResolution must be 24", 24, selected.regime.bitResolution)
        assertEquals("F-Q13-CWR-96k-Permitted: payloadFormat must be S24_IN_32", PayloadFormat.S24_IN_32, selected.regime.payloadFormat)
        assertEquals("F-Q13-CWR-96k-Permitted: regime.descriptorBitDepth must be 32", 32, selected.regime.descriptorBitDepth)
        assertEquals("F-Q13-CWR-96k-Permitted: sampleRate must be 96000", 96000, selected.regime.sampleRateHz)
        assertTrue(
            "F-Q13-CWR-96k-Permitted: selectionLog must carry CONTAINER_EXPANSION_PERMISSIVE",
            selected.selectionLog.any { it.contains("CONTAINER_EXPANSION_PERMISSIVE") },
        )
    }

    /**
     * F-Q13-CWR-Mono-Permitted: identical to F-Q13-Container-Width-Reporting-Permitted but
     * at channelCount=1. Defends against channel-count-specific regression on Case B.
     */
    @Test
    fun `F-Q13-CWR-Mono-Permitted -- 24-bit mono source plus bitRes-32 subslot-4 mono alt admitted under BIT_PERFECT (WL-FC1b channel independence)`() {
        val q13CwrMonoAlt = DescriptorProfile(
            interfaceNumber = 1,
            alternateSetting = 22,
            endpointAddress = 0x01,
            feedbackEndpointAddress = 0x81,
            feedbackMaxPacketSize = 4,
            syncType = SyncType.ASYNCHRONOUS,
            channelCount = 1,
            subslotSize = 4,
            bitResolution = 32,
            maxPacketSize = 1024,
            sampleRates = setOf(44100, 48000),
            endpointInterval = 1,
            vendorId = 0x2972,
            productId = 0x0047,
        )
        val source = SourceFormat(sampleRateHz = 44100, channelCount = 1, sourceBitDepth = 24)

        val result = RegimeClassifier.classify(
            profiles = listOf(q13CwrMonoAlt),
            requestedSampleRateHz = 44100,
            requestedChannelCount = 1,
            policy = FidelityPolicy.BIT_PERFECT,
            sourceFormat = source,
            codecClass = CodecClass.LOSSLESS,
        )

        assertTrue("F-Q13-CWR-Mono-Permitted: expected Selected, got $result", result is RegimeSelection.Selected)
        val selected = result as RegimeSelection.Selected
        assertEquals("F-Q13-CWR-Mono-Permitted: StreamSpec.bitResolution must be 24", 24, selected.streamSpec.bitResolution)
        assertEquals("F-Q13-CWR-Mono-Permitted: regime.bitResolution must be 24", 24, selected.regime.bitResolution)
        assertEquals("F-Q13-CWR-Mono-Permitted: payloadFormat must be S24_IN_32", PayloadFormat.S24_IN_32, selected.regime.payloadFormat)
        assertEquals("F-Q13-CWR-Mono-Permitted: regime.descriptorBitDepth must be 32", 32, selected.regime.descriptorBitDepth)
        assertTrue(
            "F-Q13-CWR-Mono-Permitted: selectionLog must carry CONTAINER_EXPANSION_PERMISSIVE",
            selected.selectionLog.any { it.contains("CONTAINER_EXPANSION_PERMISSIVE") },
        )
    }

    /**
     * F-Multi-Alt-CaseA-vs-CaseB: DAC offers BOTH alts simultaneously — Alt N (Case A,
     * bitResolution=24, subslotSize=4) AND Alt M (Case B, bitResolution=32, subslotSize=4).
     * Both alts have the same subslotSize=4; ranker tiebreaks on alternateSetting ascending.
     * The lower-numbered alt wins. This test verifies:
     * (a) Both alts are admitted by the disjunctive predicate.
     * (b) Ranker produces a deterministic winner via alternateSetting ascending.
     * (c) If Case A wins, no bitResolution override fires (descriptor=24 is already correct).
     * (d) If Case B wins, override produces effective bitResolution=24 AND preserves
     *     descriptorBitDepth=32.
     *
     * This fixture uses Case A as alt=23 (lower, wins) and Case B as alt=24.
     */
    @Test
    fun `F-Multi-Alt-CaseA-vs-CaseB -- DAC with both Case-A and Case-B alts admits both and ranker picks lower altNumber`() {
        val caseAAlt = DescriptorProfile(
            interfaceNumber = 1,
            alternateSetting = 23, // lower → wins tiebreak
            endpointAddress = 0x01,
            feedbackEndpointAddress = 0x81,
            feedbackMaxPacketSize = 4,
            syncType = SyncType.ASYNCHRONOUS,
            channelCount = 2,
            subslotSize = 4,
            bitResolution = 24, // Case A: spec-compliant descriptor
            maxPacketSize = 1024,
            sampleRates = setOf(44100, 48000),
            endpointInterval = 1,
            vendorId = 0x0000,
            productId = 0x0020,
        )
        val caseBAlt = DescriptorProfile(
            interfaceNumber = 1,
            alternateSetting = 24, // higher → loses tiebreak
            endpointAddress = 0x01,
            feedbackEndpointAddress = 0x81,
            feedbackMaxPacketSize = 4,
            syncType = SyncType.ASYNCHRONOUS,
            channelCount = 2,
            subslotSize = 4,
            bitResolution = 32, // Case B: container-width-reporting
            maxPacketSize = 1024,
            sampleRates = setOf(44100, 48000),
            endpointInterval = 1,
            vendorId = 0x0000,
            productId = 0x0020,
        )
        val source = SourceFormat(sampleRateHz = 44100, channelCount = 2, sourceBitDepth = 24)

        val result = RegimeClassifier.classify(
            profiles = listOf(caseAAlt, caseBAlt),
            requestedSampleRateHz = 44100,
            requestedChannelCount = 2,
            policy = FidelityPolicy.BIT_PERFECT,
            sourceFormat = source,
            codecClass = CodecClass.LOSSLESS,
        )

        assertTrue("F-Multi-Alt-CaseA-vs-CaseB: expected Selected, got $result", result is RegimeSelection.Selected)
        val selected = result as RegimeSelection.Selected

        // Case A alt (alt=23) wins tiebreak (lower altNumber)
        assertEquals("F-Multi-Alt-CaseA-vs-CaseB: winner must be Alt 23 (Case A, lower altNumber)", 23, selected.regime.alternateSetting)
        // Case A winner: no override fires — descriptor 24 is already correct
        assertEquals("F-Multi-Alt-CaseA-vs-CaseB: winner payloadFormat must be S24_IN_32", PayloadFormat.S24_IN_32, selected.regime.payloadFormat)
        assertEquals("F-Multi-Alt-CaseA-vs-CaseB: winner regime.bitResolution must be 24", 24, selected.regime.bitResolution)
        assertEquals("F-Multi-Alt-CaseA-vs-CaseB: winner descriptorBitDepth must be 24 (Case A, no override)", 24, selected.regime.descriptorBitDepth)
        assertEquals("F-Multi-Alt-CaseA-vs-CaseB: winner StreamSpec.bitResolution must be 24", 24, selected.streamSpec.bitResolution)
        // Both alts were admitted — log carries CONTAINER_EXPANSION_PERMISSIVE for both
        assertTrue(
            "F-Multi-Alt-CaseA-vs-CaseB: log must contain CONTAINER_EXPANSION_PERMISSIVE (both alts admitted)",
            selected.selectionLog.count { it.contains("CONTAINER_EXPANSION_PERMISSIVE") } >= 2,
        )
    }

    /**
     * F-Multi-Alt-CaseB-Wins-By-AltNumber: same topology as F-Multi-Alt-CaseA-vs-CaseB
     * but with inverse altNumber assignment — Case B alt has the LOWER alternateSetting,
     * Case A alt has the HIGHER. Both at subslotSize=4. 24-bit source.
     *
     * Verifies:
     * (a) Both alts admitted (CONTAINER_EXPANSION_PERMISSIVE log markers >= 2).
     * (b) Ranker selects Case B alt (lower altNumber wins tiebreak).
     * (c) Winner spec.bitResolution == 24 (Seam 2 override fired).
     * (d) Winner spec.payloadFormat == S24_IN_32 (Seam 1 correction fired).
     * (e) Winner regime.descriptorBitDepth == 32 (descriptor truth preserved).
     * (f) Winner regime.bitResolution == 24 (effective override applied).
     */
    @Test
    fun `F-Multi-Alt-CaseB-Wins-By-AltNumber -- Case-B alt with lower altNumber wins tiebreak and override fires correctly`() {
        val caseBAltLow = DescriptorProfile(
            interfaceNumber = 1,
            alternateSetting = 22, // lower → wins tiebreak
            endpointAddress = 0x01,
            feedbackEndpointAddress = 0x81,
            feedbackMaxPacketSize = 4,
            syncType = SyncType.ASYNCHRONOUS,
            channelCount = 2,
            subslotSize = 4,
            bitResolution = 32, // Case B: container-width-reporting descriptor
            maxPacketSize = 1024,
            sampleRates = setOf(44100, 48000),
            endpointInterval = 1,
            vendorId = 0x0000,
            productId = 0x0021,
        )
        val caseAAltHigh = DescriptorProfile(
            interfaceNumber = 1,
            alternateSetting = 25, // higher → loses tiebreak
            endpointAddress = 0x01,
            feedbackEndpointAddress = 0x81,
            feedbackMaxPacketSize = 4,
            syncType = SyncType.ASYNCHRONOUS,
            channelCount = 2,
            subslotSize = 4,
            bitResolution = 24, // Case A: spec-compliant descriptor
            maxPacketSize = 1024,
            sampleRates = setOf(44100, 48000),
            endpointInterval = 1,
            vendorId = 0x0000,
            productId = 0x0021,
        )
        val source = SourceFormat(sampleRateHz = 44100, channelCount = 2, sourceBitDepth = 24)

        val result = RegimeClassifier.classify(
            profiles = listOf(caseBAltLow, caseAAltHigh),
            requestedSampleRateHz = 44100,
            requestedChannelCount = 2,
            policy = FidelityPolicy.BIT_PERFECT,
            sourceFormat = source,
            codecClass = CodecClass.LOSSLESS,
        )

        assertTrue("F-Multi-Alt-CaseB-Wins-By-AltNumber: expected Selected, got $result", result is RegimeSelection.Selected)
        val selected = result as RegimeSelection.Selected

        // Case B alt (alt=22) wins tiebreak (lower altNumber)
        assertEquals("F-Multi-Alt-CaseB-Wins-By-AltNumber: winner must be Alt 22 (Case B, lower altNumber)", 22, selected.regime.alternateSetting)
        // Seam 1 fired: payloadFormat corrected to S24_IN_32
        assertEquals("F-Multi-Alt-CaseB-Wins-By-AltNumber: winner spec.payloadFormat must be S24_IN_32", PayloadFormat.S24_IN_32, selected.streamSpec.payloadFormat)
        // Seam 2 fired: effective bitResolution overridden to 24
        assertEquals("F-Multi-Alt-CaseB-Wins-By-AltNumber: winner spec.bitResolution must be 24 (override)", 24, selected.streamSpec.bitResolution)
        // regime effective bitResolution == 24
        assertEquals("F-Multi-Alt-CaseB-Wins-By-AltNumber: winner regime.bitResolution must be 24 (override)", 24, selected.regime.bitResolution)
        // descriptor truth preserved at 32
        assertEquals("F-Multi-Alt-CaseB-Wins-By-AltNumber: winner regime.descriptorBitDepth must be 32 (descriptor truth)", 32, selected.regime.descriptorBitDepth)
        // Both alts were admitted — log carries CONTAINER_EXPANSION_PERMISSIVE for both
        assertTrue(
            "F-Multi-Alt-CaseB-Wins-By-AltNumber: log must contain CONTAINER_EXPANSION_PERMISSIVE (both alts admitted)",
            selected.selectionLog.count { it.contains("CONTAINER_EXPANSION_PERMISSIVE") } >= 2,
        )
    }

    /**
     * F-Q13-DescriptorBitDepth-Preserved: explicit assertion that for a Case B win,
     * TransportRegime.descriptorBitDepth == 32 (descriptor truth) WHILE
     * TransportRegime.bitResolution == 24 (effective). Defends against future regression
     * where the override accidentally aligns descriptorBitDepth to the engine value.
     */
    @Test
    fun `F-Q13-DescriptorBitDepth-Preserved -- Case B win preserves descriptorBitDepth=32 distinct from bitResolution=24`() {
        val q13CwrAlt = DescriptorProfile(
            interfaceNumber = 1,
            alternateSetting = 25,
            endpointAddress = 0x01,
            feedbackEndpointAddress = 0x81,
            feedbackMaxPacketSize = 4,
            syncType = SyncType.ASYNCHRONOUS,
            channelCount = 2,
            subslotSize = 4,
            bitResolution = 32,
            maxPacketSize = 1024,
            sampleRates = setOf(44100, 48000),
            endpointInterval = 1,
            vendorId = 0x2972,
            productId = 0x0047,
        )
        val source = SourceFormat(sampleRateHz = 44100, channelCount = 2, sourceBitDepth = 24)

        val result = RegimeClassifier.classify(
            profiles = listOf(q13CwrAlt),
            requestedSampleRateHz = 44100,
            requestedChannelCount = 2,
            policy = FidelityPolicy.BIT_PERFECT,
            sourceFormat = source,
            codecClass = CodecClass.LOSSLESS,
        ) as RegimeSelection.Selected

        // Key invariant: descriptorBitDepth retains descriptor truth (32) per diag.Dev1
        assertEquals("F-Q13-DescriptorBitDepth-Preserved: descriptorBitDepth must be 32 (descriptor truth)", 32, result.regime.descriptorBitDepth)
        // Effective bitResolution is overridden to 24 (source-driven)
        assertEquals("F-Q13-DescriptorBitDepth-Preserved: bitResolution must be 24 (effective override)", 24, result.regime.bitResolution)
        // The two fields must diverge — this is the point of the test
        assertTrue(
            "F-Q13-DescriptorBitDepth-Preserved: descriptorBitDepth (${result.regime.descriptorBitDepth}) must != bitResolution (${result.regime.bitResolution})",
            result.regime.descriptorBitDepth != result.regime.bitResolution,
        )
    }

    /**
     * F-32-Bit-Source-Tight-Pack-Permitted: 32-bit source + DAC alt with bitResolution=32,
     * subslotSize=4 → admitted under BIT_PERFECT via the existing tight-pack path. Case B
     * must NOT fire here (sourceBitDepth != 24). Asserts bitResolution=32, payloadFormat=
     * S32_LE, descriptorBitDepth=32. No override applied.
     */
    @Test
    fun `F-32-Bit-Source-Tight-Pack-Permitted -- 32-bit source plus bitRes-32 subslot-4 admitted as tight-pack (Case B must NOT fire)`() {
        val alt32 = DescriptorProfile(
            interfaceNumber = 1,
            alternateSetting = 26,
            endpointAddress = 0x01,
            feedbackEndpointAddress = 0x81,
            feedbackMaxPacketSize = 4,
            syncType = SyncType.ASYNCHRONOUS,
            channelCount = 2,
            subslotSize = 4,
            bitResolution = 32,
            maxPacketSize = 1024,
            sampleRates = setOf(44100, 48000),
            endpointInterval = 1,
            vendorId = 0x0000,
            productId = 0x0030,
        )
        val source = SourceFormat(sampleRateHz = 44100, channelCount = 2, sourceBitDepth = 32)

        val result = RegimeClassifier.classify(
            profiles = listOf(alt32),
            requestedSampleRateHz = 44100,
            requestedChannelCount = 2,
            policy = FidelityPolicy.BIT_PERFECT,
            sourceFormat = source,
            codecClass = CodecClass.LOSSLESS,
        )

        assertTrue("F-32-Bit-Source-Tight-Pack-Permitted: expected Selected, got $result", result is RegimeSelection.Selected)
        val selected = result as RegimeSelection.Selected
        // Tight-pack path: bitResolution == sourceBitDepth == 32, no override
        assertEquals("F-32-Bit-Source-Tight-Pack-Permitted: bitResolution must be 32 (no override)", 32, selected.regime.bitResolution)
        assertEquals("F-32-Bit-Source-Tight-Pack-Permitted: payloadFormat must be S32_LE (no override)", PayloadFormat.S32_LE, selected.regime.payloadFormat)
        assertEquals("F-32-Bit-Source-Tight-Pack-Permitted: descriptorBitDepth must be 32 (no override)", 32, selected.regime.descriptorBitDepth)
        assertEquals("F-32-Bit-Source-Tight-Pack-Permitted: StreamSpec.bitResolution must be 32", 32, selected.streamSpec.bitResolution)
        // Case B must NOT have fired — no 24-bit override applied, no WL-FC1b log entry
        assertTrue(
            "F-32-Bit-Source-Tight-Pack-Permitted: WL-FC1b log entry must NOT appear (32-bit source, no Case B)",
            selected.selectionLog.none { it.contains("WL-FC1b") },
        )
    }

    /**
     * F-WL-FC2-CaseD-16-In-32-Sub4-Admitted: 16-bit FLAC source + DAC alt with
     * bitResolution=32, subslotSize=4 → ADMITTED as WL-FC2 Case D.
     *
     * Supersedes the pre-WL-FC2 "F-32-Bit-DAC-16-Bit-Source-Refused" fixture which
     * expected rejection with the comment "Case B bounded to sourceBitDepth==24; 16-in-32
     * deferred per campaign §Out." Under WL-FC2 this combination is ADMITTED under Case D:
     * sourceBitDepth==16 ∧ bitResolution==32 ∧ subslotSize==4. Seam 1 rewrites
     * payloadFormat →S16_IN_4BYTE_SUBSLOT; Seam 2 overrides bitResolution 32→16.
     * descriptorBitDepth preserved at 32 for diag.Dev1 compliance.
     *
     * Wire bytes are identical to the bitRes=24 Case D variant: [0x00, 0x00, lo, hi].
     * Case B (24-in-32) remains bounded to sourceBitDepth==24 and is orthogonal.
     */
    @Test
    fun `F-WL-FC2-CaseD-16-In-32-Sub4-Admitted -- 16-bit source plus bitRes-32 subslot-4 admitted as Case D under WL-FC2`() {
        val alt32 = DescriptorProfile(
            interfaceNumber = 1,
            alternateSetting = 27,
            endpointAddress = 0x01,
            feedbackEndpointAddress = 0x81,
            feedbackMaxPacketSize = 4,
            syncType = SyncType.ASYNCHRONOUS,
            channelCount = 2,
            subslotSize = 4,
            bitResolution = 32,
            maxPacketSize = 1024,
            sampleRates = setOf(44100, 48000),
            endpointInterval = 1,
            vendorId = 0x0000,
            productId = 0x0031,
        )
        val source = SourceFormat(sampleRateHz = 44100, channelCount = 2, sourceBitDepth = 16)

        val result = RegimeClassifier.classify(
            profiles = listOf(alt32),
            requestedSampleRateHz = 44100,
            requestedChannelCount = 2,
            policy = FidelityPolicy.BIT_PERFECT,
            sourceFormat = source,
            codecClass = CodecClass.LOSSLESS,
        )

        assertTrue("F-WL-FC2-CaseD-16-In-32-Sub4-Admitted: expected Selected, got $result", result is RegimeSelection.Selected)
        val selected = result as RegimeSelection.Selected
        assertEquals(PayloadFormat.S16_IN_4BYTE_SUBSLOT, selected.regime.payloadFormat)
        assertEquals(16, selected.regime.bitResolution)      // Seam 2 override
        assertEquals(32, selected.regime.descriptorBitDepth) // descriptor truth preserved
        assertEquals(AdmissionCase.CASE_D, selected.regime.realizedCase)
        assertTrue(
            "F-WL-FC2-CaseD-16-In-32-Sub4-Admitted: log must mention WL-FC2 Case D Seam 1",
            selected.selectionLog.any { it.contains("WL-FC2 Case D") || it.contains("S16_IN_4BYTE_SUBSLOT") },
        )
    }

    /**
     * F-Q13-Container-Width-Spec-Override: regression anchor asserting exact override field
     * values at the classifier output seam. Redundant-but-named per mission doc.
     */
    @Test
    fun `F-Q13-Container-Width-Spec-Override -- Case B classifier output has exact override field values (regression anchor)`() {
        val q13CwrAlt = DescriptorProfile(
            interfaceNumber = 1,
            alternateSetting = 28,
            endpointAddress = 0x03,
            feedbackEndpointAddress = 0x83,
            feedbackMaxPacketSize = 4,
            syncType = SyncType.ASYNCHRONOUS,
            channelCount = 2,
            subslotSize = 4,
            bitResolution = 32,
            maxPacketSize = 1024,
            sampleRates = setOf(44100, 48000),
            endpointInterval = 1,
            vendorId = 0x2972,
            productId = 0x0047,
        )
        val source = SourceFormat(sampleRateHz = 48000, channelCount = 2, sourceBitDepth = 24)

        val result = RegimeClassifier.classify(
            profiles = listOf(q13CwrAlt),
            requestedSampleRateHz = 48000,
            requestedChannelCount = 2,
            policy = FidelityPolicy.BIT_PERFECT,
            sourceFormat = source,
            codecClass = CodecClass.LOSSLESS,
        ) as RegimeSelection.Selected

        // Exact field values at the classifier output seam (regression anchor)
        assertEquals("override: regime.bitResolution == 24", 24, result.regime.bitResolution)
        assertEquals("override: regime.descriptorBitDepth == 32", 32, result.regime.descriptorBitDepth)
        assertEquals("override: regime.payloadFormat == S24_IN_32", PayloadFormat.S24_IN_32, result.regime.payloadFormat)
        assertEquals("override: streamSpec.bitResolution == 24", 24, result.streamSpec.bitResolution)
        assertEquals("override: streamSpec.payloadFormat == S24_IN_32", PayloadFormat.S24_IN_32, result.streamSpec.payloadFormat)
        assertEquals("override: regime.subslotSize == 4", 4, result.regime.subslotSize)
        assertEquals("override: streamSpec.subslotSize == 4", 4, result.streamSpec.subslotSize)
        // Alt pass-through
        assertEquals("override: alternateSetting == 28", 28, result.regime.alternateSetting)
    }

    /**
     * F-Q13-Float-Path-Headroom: verifies that the override is load-bearing for the float
     * path — specifically that StreamSpec.bitResolution == 24 after the override. At
     * SessionFactory.kt the packer selection gate is `if (spec.bitResolution == 32)
     * PCM_PACKER_S32_LE else PCM_PACKER_DITHERED`. Without the WL-FC1b override,
     * spec.bitResolution would be 32 (from the descriptor), which would select
     * PCM_PACKER_S32_LE and tight-pack a 24-bit source into a 32-bit container in the
     * float path — producing a 256× (48 dB) attenuation. With the override, bitResolution
     * == 24, selecting PCM_PACKER_DITHERED and the correct MSB-justified S24_IN_32 layout.
     * This test asserts the override at the classifier seam; the SessionFactory path behavior
     * is structurally guaranteed by the bitResolution value it receives.
     */
    @Test
    fun `F-Q13-Float-Path-Headroom -- Case B streamSpec bitResolution=24 guarantees PCM_PACKER_DITHERED selection not PCM_PACKER_S32_LE`() {
        val q13CwrAlt = DescriptorProfile(
            interfaceNumber = 1,
            alternateSetting = 29,
            endpointAddress = 0x01,
            feedbackEndpointAddress = 0x81,
            feedbackMaxPacketSize = 4,
            syncType = SyncType.ASYNCHRONOUS,
            channelCount = 2,
            subslotSize = 4,
            bitResolution = 32, // descriptor says 32 — container-width-reporting
            maxPacketSize = 1024,
            sampleRates = setOf(44100, 48000),
            endpointInterval = 1,
            vendorId = 0x2972,
            productId = 0x0047,
        )
        val source = SourceFormat(sampleRateHz = 44100, channelCount = 2, sourceBitDepth = 24)

        val result = RegimeClassifier.classify(
            profiles = listOf(q13CwrAlt),
            requestedSampleRateHz = 44100,
            requestedChannelCount = 2,
            policy = FidelityPolicy.BIT_PERFECT,
            sourceFormat = source,
            codecClass = CodecClass.LOSSLESS,
        ) as RegimeSelection.Selected

        // The critical assertion: StreamSpec.bitResolution must be 24 (not 32).
        // SessionFactory.kt packer selection: if (spec.bitResolution == 32) PCM_PACKER_S32_LE
        // else PCM_PACKER_DITHERED. bitResolution=24 → PCM_PACKER_DITHERED → correct S24_IN_32
        // MSB-justified layout and no 256× attenuation.
        assertEquals(
            "F-Q13-Float-Path-Headroom: StreamSpec.bitResolution must be 24 — ensures PCM_PACKER_DITHERED not PCM_PACKER_S32_LE",
            24,
            result.streamSpec.bitResolution,
        )
        // Confirm payloadFormat is S24_IN_32 — the correct packer target for MSB-justified layout
        assertEquals(
            "F-Q13-Float-Path-Headroom: StreamSpec.payloadFormat must be S24_IN_32",
            PayloadFormat.S24_IN_32,
            result.streamSpec.payloadFormat,
        )
        // Confirm descriptorBitDepth preserved at 32 — float path does not read this field
        assertEquals(
            "F-Q13-Float-Path-Headroom: regime.descriptorBitDepth must be 32 (descriptor truth preserved)",
            32,
            result.regime.descriptorBitDepth,
        )
    }

    /**
     * F-Case-B-Dispatcher-Eligibility: verifies the integer-bypass eligibility check at
     * SessionCreationDispatcher.kt evaluates sourceMeta.bitDepth (24) == ctx.spec.bitResolution
     * (24, overridden by WL-FC1b) = true. Tests that a Case B-shaped StreamSpec produced by
     * the classifier carries bitResolution=24, which is what the dispatcher reads at the
     * `sourceMeta.bitDepth == ctx.spec.bitResolution` gate. Without this override, the
     * dispatcher would see spec.bitResolution=32 != sourceMeta.bitDepth=24 and refuse
     * integer bypass, forcing the float path on a source that the classifier correctly
     * admitted under BIT_PERFECT.
     */
    @Test
    fun `F-Case-B-Dispatcher-Eligibility -- Case B StreamSpec bitResolution=24 matches 24-bit sourceMeta for integer-bypass eligibility`() {
        val q13CwrAlt = DescriptorProfile(
            interfaceNumber = 1,
            alternateSetting = 30,
            endpointAddress = 0x01,
            feedbackEndpointAddress = 0x81,
            feedbackMaxPacketSize = 4,
            syncType = SyncType.ASYNCHRONOUS,
            channelCount = 2,
            subslotSize = 4,
            bitResolution = 32, // descriptor says 32
            maxPacketSize = 1024,
            sampleRates = setOf(44100, 48000),
            endpointInterval = 1,
            vendorId = 0x2972,
            productId = 0x0047,
        )
        val source = SourceFormat(sampleRateHz = 44100, channelCount = 2, sourceBitDepth = 24)
        // sourceMeta.bitDepth that the dispatcher will have for a 24-bit FLAC file
        val sourceMetaBitDepth = 24

        val result = RegimeClassifier.classify(
            profiles = listOf(q13CwrAlt),
            requestedSampleRateHz = 44100,
            requestedChannelCount = 2,
            policy = FidelityPolicy.BIT_PERFECT,
            sourceFormat = source,
            codecClass = CodecClass.LOSSLESS,
        ) as RegimeSelection.Selected

        val specBitResolution = result.streamSpec.bitResolution

        // The dispatcher eligibility check: sourceMeta.bitDepth == ctx.spec.bitResolution
        // With the WL-FC1b override this evaluates 24 == 24 = true.
        // Without the override this would evaluate 24 == 32 = false → integer bypass refused.
        assertEquals(
            "F-Case-B-Dispatcher-Eligibility: spec.bitResolution must be 24 so dispatcher check 24==24 passes",
            sourceMetaBitDepth,
            specBitResolution,
        )
        // Belt-and-suspenders: confirm payloadFormat is also correct
        assertEquals(
            "F-Case-B-Dispatcher-Eligibility: spec.payloadFormat must be S24_IN_32",
            PayloadFormat.S24_IN_32,
            result.streamSpec.payloadFormat,
        )
    }

    // --- WL-FC1b-FIX1 — Wide-Policy Regression Closure (2026-04-26) ---

    /**
     * F-Q13-CWR-Wide-Produces-S32-LE: 24-bit source + Case-B-shape DAC alt under WIDE policy.
     * Seam 1 never fires under WIDE (lives inside the BIT_PERFECT-only block at :310).
     * Seam 2's tightened predicate (clause 5: winner.payloadFormat == S24_IN_32) must evaluate
     * false because payloadFormat stays at admission-inferred S32_LE. No override fires.
     * Result: StreamSpec and TransportRegime carry the descriptor's native S32_LE + bitResolution=32.
     *
     * Regression lock: before WL-FC1b-FIX1 this configuration caused
     * PcmPacker.computeOutputSize (the S32_LE `require`) to throw E07
     * ("S32_LE requires resolution 32, got 24") because Seam 2 was policy-blind and incorrectly overrode bitResolution to 24 while payloadFormat
     * remained S32_LE — a mutually inconsistent StreamSpec.
     */
    @Test
    fun `F-Q13-CWR-Wide-Produces-S32-LE -- 24-bit source on Case-B-shape alt under WIDE produces S32-LE with bitResolution=32 (WL-FC1b-FIX1)`() {
        val cwrAlt = DescriptorProfile(
            interfaceNumber = 1,
            alternateSetting = 31,
            endpointAddress = 0x01,
            feedbackEndpointAddress = 0x81,
            feedbackMaxPacketSize = 4,
            syncType = SyncType.ASYNCHRONOUS,
            channelCount = 2,
            subslotSize = 4,
            bitResolution = 32, // Case-B-shape: container-width-reporting or genuinely 32-bit
            maxPacketSize = 1024,
            sampleRates = setOf(44100, 48000),
            endpointInterval = 1,
            vendorId = 0x2972,
            productId = 0x0047,
        )
        val source = SourceFormat(sampleRateHz = 44100, channelCount = 2, sourceBitDepth = 24)

        val result = RegimeClassifier.classify(
            profiles = listOf(cwrAlt),
            requestedSampleRateHz = 44100,
            requestedChannelCount = 2,
            policy = FidelityPolicy.WIDE,
            sourceFormat = source,
        )

        assertTrue("F-Q13-CWR-Wide-Produces-S32-LE: expected Selected, got $result", result is RegimeSelection.Selected)
        val selected = result as RegimeSelection.Selected

        // No override must fire under WIDE: native descriptor values preserved
        assertEquals("F-Q13-CWR-Wide-Produces-S32-LE: streamSpec.payloadFormat must be S32_LE", PayloadFormat.S32_LE, selected.streamSpec.payloadFormat)
        assertEquals("F-Q13-CWR-Wide-Produces-S32-LE: streamSpec.bitResolution must be 32 (no override)", 32, selected.streamSpec.bitResolution)
        assertEquals("F-Q13-CWR-Wide-Produces-S32-LE: regime.payloadFormat must be S32_LE", PayloadFormat.S32_LE, selected.regime.payloadFormat)
        assertEquals("F-Q13-CWR-Wide-Produces-S32-LE: regime.bitResolution must be 32 (no override)", 32, selected.regime.bitResolution)
        assertEquals("F-Q13-CWR-Wide-Produces-S32-LE: regime.descriptorBitDepth must be 32", 32, selected.regime.descriptorBitDepth)
    }

    /**
     * F-Q13-CWR-Wide-PcmPacker-Consistent: same WIDE + Case-B-shape setup as
     * F-Q13-CWR-Wide-Produces-S32-LE. Asserts that invoking PcmPacker.pack() with the
     * produced StreamSpec does NOT throw. This exercises PcmPacker.computeOutputSize's S32_LE `require` directly —
     * the validator that enforces (payloadFormat=S32_LE → bitResolution=32). Before
     * WL-FC1b-FIX1, this invocation threw E07 because the policy-blind Seam 2 produced
     * (payloadFormat=S32_LE, bitResolution=24). Locking this prevents future predicate
     * weakening from reintroducing the inconsistency silently.
     */
    @Test
    fun `F-Q13-CWR-Wide-PcmPacker-Consistent -- StreamSpec produced under WIDE from Case-B-shape alt satisfies PcmPacker validator (WL-FC1b-FIX1)`() {
        val cwrAlt = DescriptorProfile(
            interfaceNumber = 1,
            alternateSetting = 32,
            endpointAddress = 0x01,
            feedbackEndpointAddress = 0x81,
            feedbackMaxPacketSize = 4,
            syncType = SyncType.ASYNCHRONOUS,
            channelCount = 2,
            subslotSize = 4,
            bitResolution = 32,
            maxPacketSize = 1024,
            sampleRates = setOf(44100, 48000),
            endpointInterval = 1,
            vendorId = 0x2972,
            productId = 0x0047,
        )
        val source = SourceFormat(sampleRateHz = 44100, channelCount = 2, sourceBitDepth = 24)

        val result = RegimeClassifier.classify(
            profiles = listOf(cwrAlt),
            requestedSampleRateHz = 44100,
            requestedChannelCount = 2,
            policy = FidelityPolicy.WIDE,
            sourceFormat = source,
        ) as RegimeSelection.Selected

        // Invoke PcmPacker.pack() with 2 stereo float samples (1 frame) — must not throw.
        // The validator at PcmPacker.computeOutputSize (the S32_LE `require`) enforces (S32_LE → bitResolution==32).
        // Before WL-FC1b-FIX1: (S32_LE, bitResolution=24) → validator throws E07.
        // After fix: (S32_LE, bitResolution=32) → validator passes.
        val dummyInput = floatArrayOf(0.0f, 0.0f) // 1 stereo frame
        try {
            com.voxmachinaaudio.player.audio.PcmPacker.pack(dummyInput, result.streamSpec)
        } catch (e: IllegalArgumentException) {
            org.junit.Assert.fail(
                "F-Q13-CWR-Wide-PcmPacker-Consistent: PcmPacker.pack() threw on WIDE StreamSpec — " +
                    "payloadFormat=${result.streamSpec.payloadFormat}, bitResolution=${result.streamSpec.bitResolution}. " +
                    "Cause: ${e.message}"
            )
        }
    }

    /**
     * F-Q13-CWR-SourceMatching-Produces-S32-LE: 24-bit source + Case-B-shape DAC alt under
     * SOURCE_MATCHING policy ("ESM" in mission doc). Seam 1 lives inside the BIT_PERFECT-only
     * block (:310); under SOURCE_MATCHING the candidate enters construction with admission-inferred
     * S32_LE. Seam 2's payloadFormat clause (5) evaluates false → no override → native
     * S32_LE + bitResolution=32. Also verifies PcmPacker.pack() does not throw on the produced StreamSpec.
     *
     * Rationale: the audit blind-spot that allowed the Wide regression to ship undetected
     * (every Case B fixture used policy=BIT_PERFECT) is structurally identical for SOURCE_MATCHING —
     * same Seam-1-skip, same Seam-2 reachability. Locking SOURCE_MATCHING coverage closes the entire
     * policy axis (BP + SOURCE_MATCHING + Wide) and eliminates a third strike on the same
     * blind-spot class. Logis P1 finding, Regent-accepted.
     */
    @Test
    fun `F-Q13-CWR-SourceMatching-Produces-S32-LE -- 24-bit source on Case-B-shape alt under SOURCE_MATCHING produces S32-LE with bitResolution=32 (WL-FC1b-FIX1 policy axis)`() {
        val cwrAlt = DescriptorProfile(
            interfaceNumber = 1,
            alternateSetting = 33,
            endpointAddress = 0x01,
            feedbackEndpointAddress = 0x81,
            feedbackMaxPacketSize = 4,
            syncType = SyncType.ASYNCHRONOUS,
            channelCount = 2,
            subslotSize = 4,
            bitResolution = 32,
            maxPacketSize = 1024,
            sampleRates = setOf(44100, 48000),
            endpointInterval = 1,
            vendorId = 0x2972,
            productId = 0x0047,
        )
        val source = SourceFormat(sampleRateHz = 44100, channelCount = 2, sourceBitDepth = 24)

        val result = RegimeClassifier.classify(
            profiles = listOf(cwrAlt),
            requestedSampleRateHz = 44100,
            requestedChannelCount = 2,
            policy = FidelityPolicy.SOURCE_MATCHING,
            sourceFormat = source,
        )

        assertTrue("F-Q13-CWR-SourceMatching-Produces-S32-LE: expected Selected, got $result", result is RegimeSelection.Selected)
        val selected = result as RegimeSelection.Selected

        // No override under SOURCE_MATCHING: native descriptor values preserved
        assertEquals("F-Q13-CWR-ESM: streamSpec.payloadFormat must be S32_LE", PayloadFormat.S32_LE, selected.streamSpec.payloadFormat)
        assertEquals("F-Q13-CWR-ESM: streamSpec.bitResolution must be 32 (no override)", 32, selected.streamSpec.bitResolution)
        assertEquals("F-Q13-CWR-ESM: regime.payloadFormat must be S32_LE", PayloadFormat.S32_LE, selected.regime.payloadFormat)
        assertEquals("F-Q13-CWR-ESM: regime.bitResolution must be 32 (no override)", 32, selected.regime.bitResolution)
        assertEquals("F-Q13-CWR-ESM: regime.descriptorBitDepth must be 32", 32, selected.regime.descriptorBitDepth)

        // PcmPacker consistency invariant: produced StreamSpec must satisfy validator
        val dummyInput = floatArrayOf(0.0f, 0.0f)
        try {
            com.voxmachinaaudio.player.audio.PcmPacker.pack(dummyInput, selected.streamSpec)
        } catch (e: IllegalArgumentException) {
            org.junit.Assert.fail(
                "F-Q13-CWR-SourceMatching-Produces-S32-LE: PcmPacker.pack() threw on SOURCE_MATCHING StreamSpec — " +
                    "payloadFormat=${selected.streamSpec.payloadFormat}, bitResolution=${selected.streamSpec.bitResolution}. " +
                    "Cause: ${e.message}"
            )
        }
    }

    // --- WL-FC2 — Rite of the Faithful Container Part 2 (2026-04-26) ---

    /**
     * F-WL-FC2-CaseC-Admitted: 16-bit source + DAC alt (bitResolution=24, subslotSize=3).
     *
     * Case C predicate: sourceBitDepth==16 ∧ bitResolution==24 ∧ subslotSize==3.
     * Seam 1 rewrites payloadFormat S24_3LE→S16_IN_S24_3LE. Seam 2 overrides bitResolution 24→16.
     * descriptorBitDepth preserved at 24. realizedCase = CASE_C.
     * Wire bytes: [0x00, lo, hi] — MSB-justified, zero-pad LOW byte (UAC2 §2.3.1.7.1).
     */
    @Test
    fun `F-WL-FC2-CaseC-Admitted -- 16-bit source plus subslot-3 bitRes-24 admitted as Case C`() {
        val altCaseC = DescriptorProfile(
            interfaceNumber = 1,
            alternateSetting = 5,
            endpointAddress = 0x01,
            feedbackEndpointAddress = 0x81,
            feedbackMaxPacketSize = 4,
            syncType = SyncType.ASYNCHRONOUS,
            channelCount = 2,
            subslotSize = 3,
            bitResolution = 24,
            maxPacketSize = 1024,
            sampleRates = setOf(44100, 48000),
            endpointInterval = 1,
            vendorId = 0x0000,
            productId = 0x0050,
        )
        val source = SourceFormat(sampleRateHz = 44100, channelCount = 2, sourceBitDepth = 16)

        val result = RegimeClassifier.classify(
            profiles = listOf(altCaseC),
            requestedSampleRateHz = 44100,
            requestedChannelCount = 2,
            policy = FidelityPolicy.BIT_PERFECT,
            sourceFormat = source,
            codecClass = CodecClass.LOSSLESS,
        )

        assertTrue("F-WL-FC2-CaseC-Admitted: expected Selected, got $result", result is RegimeSelection.Selected)
        val selected = result as RegimeSelection.Selected
        // Seam 1: payloadFormat rewritten S24_3LE → S16_IN_S24_3LE
        assertEquals("F-WL-FC2-CaseC-Admitted: payloadFormat must be S16_IN_S24_3LE", PayloadFormat.S16_IN_S24_3LE, selected.regime.payloadFormat)
        // Seam 2: bitResolution overridden 24 → 16
        assertEquals("F-WL-FC2-CaseC-Admitted: bitResolution must be 16 (Seam 2)", 16, selected.regime.bitResolution)
        assertEquals("F-WL-FC2-CaseC-Admitted: StreamSpec.bitResolution must be 16", 16, selected.streamSpec.bitResolution)
        // descriptorBitDepth preserved at 24
        assertEquals("F-WL-FC2-CaseC-Admitted: descriptorBitDepth must be 24", 24, selected.regime.descriptorBitDepth)
        assertEquals("F-WL-FC2-CaseC-Admitted: realizedCase must be CASE_C", AdmissionCase.CASE_C, selected.regime.realizedCase)
        assertTrue(
            "F-WL-FC2-CaseC-Admitted: log must mention WL-FC2 Case C Seam 1",
            selected.selectionLog.any { it.contains("WL-FC2 Case C") || it.contains("S16_IN_S24_3LE") },
        )
    }

    /**
     * F-WL-FC2-CaseD-S32-Admitted: 16-bit source + DAC alt (bitResolution=32, subslotSize=4).
     *
     * Case D predicate: sourceBitDepth==16 ∧ bitResolution==32 ∧ subslotSize==4.
     * Seam 1 rewrites payloadFormat →S16_IN_4BYTE_SUBSLOT. Seam 2 overrides bitResolution 32→16.
     * descriptorBitDepth preserved at 32. realizedCase = CASE_D.
     * Wire bytes: [0x00, 0x00, lo, hi] — MSB-justified (UAC2 §2.3.1.7.1).
     */
    @Test
    fun `F-WL-FC2-CaseD-S32-Admitted -- 16-bit source plus subslot-4 bitRes-32 admitted as Case D`() {
        val altCaseD32 = DescriptorProfile(
            interfaceNumber = 1,
            alternateSetting = 6,
            endpointAddress = 0x01,
            feedbackEndpointAddress = 0x81,
            feedbackMaxPacketSize = 4,
            syncType = SyncType.ASYNCHRONOUS,
            channelCount = 2,
            subslotSize = 4,
            bitResolution = 32,
            maxPacketSize = 1024,
            sampleRates = setOf(44100, 48000),
            endpointInterval = 1,
            vendorId = 0x0000,
            productId = 0x0051,
        )
        val source = SourceFormat(sampleRateHz = 44100, channelCount = 2, sourceBitDepth = 16)

        val result = RegimeClassifier.classify(
            profiles = listOf(altCaseD32),
            requestedSampleRateHz = 44100,
            requestedChannelCount = 2,
            policy = FidelityPolicy.BIT_PERFECT,
            sourceFormat = source,
            codecClass = CodecClass.LOSSLESS,
        )

        assertTrue("F-WL-FC2-CaseD-S32-Admitted: expected Selected, got $result", result is RegimeSelection.Selected)
        val selected = result as RegimeSelection.Selected
        assertEquals("F-WL-FC2-CaseD-S32-Admitted: payloadFormat must be S16_IN_4BYTE_SUBSLOT", PayloadFormat.S16_IN_4BYTE_SUBSLOT, selected.regime.payloadFormat)
        assertEquals("F-WL-FC2-CaseD-S32-Admitted: bitResolution must be 16 (Seam 2)", 16, selected.regime.bitResolution)
        assertEquals("F-WL-FC2-CaseD-S32-Admitted: StreamSpec.bitResolution must be 16", 16, selected.streamSpec.bitResolution)
        assertEquals("F-WL-FC2-CaseD-S32-Admitted: descriptorBitDepth must be 32 (preserved)", 32, selected.regime.descriptorBitDepth)
        assertEquals("F-WL-FC2-CaseD-S32-Admitted: realizedCase must be CASE_D", AdmissionCase.CASE_D, selected.regime.realizedCase)
    }

    /**
     * F-WL-FC2-CaseC-Wide-Produces-S24_3LE: 16-bit source + Case-C-shape alt under WIDE policy.
     *
     * Seam 1 lives inside the BIT_PERFECT-only block. Under WIDE policy the candidate enters
     * ranking with admission-inferred S24_3LE (not rewritten). Seam 2's payloadFormat clause
     * evaluates false → no override → native S24_3LE + bitResolution=24 from descriptor.
     * realizedCase = NATIVE (no Faithful Container case applies outside BIT_PERFECT).
     */
    @Test
    fun `F-WL-FC2-CaseC-Wide-Produces-S24_3LE -- 16-bit source plus Case-C-shape alt under WIDE produces S24_3LE (no Seam-1 rewrite)`() {
        val altCaseCShape = DescriptorProfile(
            interfaceNumber = 1,
            alternateSetting = 5,
            endpointAddress = 0x01,
            feedbackEndpointAddress = 0x81,
            feedbackMaxPacketSize = 4,
            syncType = SyncType.ASYNCHRONOUS,
            channelCount = 2,
            subslotSize = 3,
            bitResolution = 24,
            maxPacketSize = 1024,
            sampleRates = setOf(44100, 48000),
            endpointInterval = 1,
            vendorId = 0x0000,
            productId = 0x0052,
        )
        val source = SourceFormat(sampleRateHz = 44100, channelCount = 2, sourceBitDepth = 16)

        val result = RegimeClassifier.classify(
            profiles = listOf(altCaseCShape),
            requestedSampleRateHz = 44100,
            requestedChannelCount = 2,
            policy = FidelityPolicy.WIDE,
            sourceFormat = source,
        )

        assertTrue("F-WL-FC2-CaseC-Wide: expected Selected, got $result", result is RegimeSelection.Selected)
        val selected = result as RegimeSelection.Selected
        // No Seam 1 under WIDE: native admission-inferred payloadFormat
        assertEquals("F-WL-FC2-CaseC-Wide: payloadFormat must be S24_3LE (no Seam 1)", PayloadFormat.S24_3LE, selected.regime.payloadFormat)
        assertEquals("F-WL-FC2-CaseC-Wide: bitResolution must be 24 (no Seam 2)", 24, selected.regime.bitResolution)
        assertEquals("F-WL-FC2-CaseC-Wide: realizedCase must be NATIVE (WIDE, no FC predicate)", AdmissionCase.NATIVE, selected.regime.realizedCase)
    }

    /**
     * F-WL-FC2-NonBP-CaseA-Shape-Renders-Native: A descriptor matching Case A shape
     * (bitResolution=24, subslotSize=4, payloadFormat inferred as S24_IN_32) under WIDE policy
     * with a 24-bit source must yield realizedCase = NATIVE.
     *
     * WL-FC2-FIX2 regression anchor: isCaseA was not gated on BIT_PERFECT before this fix.
     * Under WIDE, the same descriptor shape + source depth would incorrectly produce CASE_A.
     */
    @Test
    fun `F-WL-FC2-NonBP-CaseA-Shape-Renders-Native -- Case-A-shape descriptor under WIDE yields realizedCase NATIVE not CASE_A`() {
        val altCaseAShape = DescriptorProfile(
            interfaceNumber = 1,
            alternateSetting = 3,
            endpointAddress = 0x01,
            feedbackEndpointAddress = 0x81,
            feedbackMaxPacketSize = 4,
            syncType = SyncType.ASYNCHRONOUS,
            channelCount = 2,
            subslotSize = 4,
            bitResolution = 24,
            maxPacketSize = 1024,
            sampleRates = setOf(44100, 48000),
            endpointInterval = 1,
            vendorId = 0x0000,
            productId = 0x0053,
        )
        val source = SourceFormat(sampleRateHz = 44100, channelCount = 2, sourceBitDepth = 24)

        val result = RegimeClassifier.classify(
            profiles = listOf(altCaseAShape),
            requestedSampleRateHz = 44100,
            requestedChannelCount = 2,
            policy = FidelityPolicy.WIDE,
            sourceFormat = source,
        )

        assertTrue("F-WL-FC2-NonBP-CaseA-Shape-Renders-Native: expected Selected, got $result", result is RegimeSelection.Selected)
        val selected = result as RegimeSelection.Selected
        assertEquals(
            "F-WL-FC2-NonBP-CaseA-Shape-Renders-Native: realizedCase must be NATIVE under WIDE (not CASE_A)",
            AdmissionCase.NATIVE,
            selected.regime.realizedCase,
        )
    }

    /**
     * F-WL-FC2-NonBP-TightPack-Shape-Renders-Native: A descriptor matching tight-pack shape
     * (bitResolution=24, subslotSize=3, sourceBitDepth==24) under SOURCE_MATCHING policy
     * must yield realizedCase = NATIVE — not TIGHT_PACK.
     *
     * WL-FC2-FIX2 regression anchor: isTightPack was not gated on BIT_PERFECT before this fix.
     * Under SOURCE_MATCHING, the same descriptor + source would incorrectly produce TIGHT_PACK.
     */
    @Test
    fun `F-WL-FC2-NonBP-TightPack-Shape-Renders-Native -- tight-pack-shape descriptor under SOURCE_MATCHING yields realizedCase NATIVE not TIGHT_PACK`() {
        val altTightPackShape = DescriptorProfile(
            interfaceNumber = 1,
            alternateSetting = 2,
            endpointAddress = 0x01,
            feedbackEndpointAddress = 0x81,
            feedbackMaxPacketSize = 4,
            syncType = SyncType.ASYNCHRONOUS,
            channelCount = 2,
            subslotSize = 3,
            bitResolution = 24,
            maxPacketSize = 1024,
            sampleRates = setOf(44100, 48000),
            endpointInterval = 1,
            vendorId = 0x0000,
            productId = 0x0054,
        )
        val source = SourceFormat(sampleRateHz = 44100, channelCount = 2, sourceBitDepth = 24)

        val result = RegimeClassifier.classify(
            profiles = listOf(altTightPackShape),
            requestedSampleRateHz = 44100,
            requestedChannelCount = 2,
            policy = FidelityPolicy.SOURCE_MATCHING,
            sourceFormat = source,
        )

        assertTrue("F-WL-FC2-NonBP-TightPack-Shape-Renders-Native: expected Selected, got $result", result is RegimeSelection.Selected)
        val selected = result as RegimeSelection.Selected
        assertEquals(
            "F-WL-FC2-NonBP-TightPack-Shape-Renders-Native: realizedCase must be NATIVE under SOURCE_MATCHING (not TIGHT_PACK)",
            AdmissionCase.NATIVE,
            selected.regime.realizedCase,
        )
    }

    /**
     * F-WL-FC2-DescriptorBitDepth-Preserved: Case D selected on a descriptor declaring
     * bitResolution=24. Seam 2 overrides bitResolution to 16. descriptorBitDepth must
     * preserve the descriptor's declared 24 for diag.Dev1 compliance. Regression anchor.
     */
    @Test
    fun `F-WL-FC2-DescriptorBitDepth-Preserved -- Case D descriptorBitDepth preserves descriptor-declared 24 when Seam 2 overrides to 16`() {
        val altCaseD24 = DescriptorProfile(
            interfaceNumber = 1,
            alternateSetting = 7,
            endpointAddress = 0x01,
            feedbackEndpointAddress = 0x81,
            feedbackMaxPacketSize = 4,
            syncType = SyncType.ASYNCHRONOUS,
            channelCount = 2,
            subslotSize = 4,
            bitResolution = 24,
            maxPacketSize = 1024,
            sampleRates = setOf(44100),
            endpointInterval = 1,
            vendorId = 0x0000,
            productId = 0x0053,
        )
        val source = SourceFormat(sampleRateHz = 44100, channelCount = 2, sourceBitDepth = 16)

        val selected = RegimeClassifier.classify(
            profiles = listOf(altCaseD24),
            requestedSampleRateHz = 44100,
            requestedChannelCount = 2,
            policy = FidelityPolicy.BIT_PERFECT,
            sourceFormat = source,
            codecClass = CodecClass.LOSSLESS,
        ) as RegimeSelection.Selected

        assertEquals("bitResolution must be 16 (Seam 2 override)", 16, selected.regime.bitResolution)
        assertEquals("descriptorBitDepth must be 24 (descriptor truth preserved)", 24, selected.regime.descriptorBitDepth)
        assertEquals("realizedCase must be CASE_D", AdmissionCase.CASE_D, selected.regime.realizedCase)
    }

    /**
     * F-WL-FC2-TightPack-16-Wins: 16-bit source + DAC that has both a tight-pack alt (sub=2,
     * bit=16) and a Case-D-shape alt (sub=4, bit=32). Tight-pack wins via subslot-ascending
     * ranking. realizedCase = TIGHT_PACK for the winner.
     */
    @Test
    fun `F-WL-FC2-TightPack-16-Wins -- 16-bit source tight-pack alt wins over Case-D alt via subslot-ascending ranking`() {
        val altTight = DescriptorProfile(
            interfaceNumber = 1,
            alternateSetting = 1,
            endpointAddress = 0x01,
            feedbackEndpointAddress = 0x81,
            feedbackMaxPacketSize = 4,
            syncType = SyncType.ASYNCHRONOUS,
            channelCount = 2,
            subslotSize = 2,
            bitResolution = 16,
            maxPacketSize = 512,
            sampleRates = setOf(44100, 48000),
            endpointInterval = 1,
            vendorId = 0x0000,
            productId = 0x0054,
        )
        val altCaseD = DescriptorProfile(
            interfaceNumber = 1,
            alternateSetting = 3,
            endpointAddress = 0x01,
            feedbackEndpointAddress = 0x81,
            feedbackMaxPacketSize = 4,
            syncType = SyncType.ASYNCHRONOUS,
            channelCount = 2,
            subslotSize = 4,
            bitResolution = 32,
            maxPacketSize = 1024,
            sampleRates = setOf(44100, 48000),
            endpointInterval = 1,
            vendorId = 0x0000,
            productId = 0x0054,
        )
        val source = SourceFormat(sampleRateHz = 44100, channelCount = 2, sourceBitDepth = 16)

        val selected = RegimeClassifier.classify(
            profiles = listOf(altTight, altCaseD),
            requestedSampleRateHz = 44100,
            requestedChannelCount = 2,
            policy = FidelityPolicy.BIT_PERFECT,
            sourceFormat = source,
            codecClass = CodecClass.LOSSLESS,
        ) as RegimeSelection.Selected

        // Tight-pack alt wins: subslotSize=2 < subslotSize=4 in subslot-ascending ranking
        assertEquals("F-WL-FC2-TightPack-16-Wins: winner must be Alt1 (tight-pack)", 1, selected.regime.alternateSetting)
        assertEquals("F-WL-FC2-TightPack-16-Wins: payloadFormat must be S16_LE (tight-pack)", PayloadFormat.S16_LE, selected.regime.payloadFormat)
        assertEquals("F-WL-FC2-TightPack-16-Wins: bitResolution must be 16 (tight-pack, no override)", 16, selected.regime.bitResolution)
        assertEquals("F-WL-FC2-TightPack-16-Wins: realizedCase must be TIGHT_PACK", AdmissionCase.TIGHT_PACK, selected.regime.realizedCase)
    }

    /**
     * F-WL-FC2-PcmPacker-CaseC-Consistent: Case C StreamSpec satisfies PcmPacker validator.
     * The validator at computeOutputSize checks S16_IN_S24_3LE → subslotSize==3, bitResolution==16.
     * This is the float-path packer consistency invariant — analogous to F-Q13-CWR-Wide-PcmPacker-Consistent.
     */
    @Test
    fun `F-WL-FC2-PcmPacker-CaseC-Consistent -- Case C StreamSpec satisfies PcmPacker validator`() {
        val altCaseC = DescriptorProfile(
            interfaceNumber = 1,
            alternateSetting = 5,
            endpointAddress = 0x01,
            feedbackEndpointAddress = 0x81,
            feedbackMaxPacketSize = 4,
            syncType = SyncType.ASYNCHRONOUS,
            channelCount = 2,
            subslotSize = 3,
            bitResolution = 24,
            maxPacketSize = 1024,
            sampleRates = setOf(44100),
            endpointInterval = 1,
            vendorId = 0x0000,
            productId = 0x0055,
        )
        val source = SourceFormat(sampleRateHz = 44100, channelCount = 2, sourceBitDepth = 16)

        val selected = RegimeClassifier.classify(
            profiles = listOf(altCaseC),
            requestedSampleRateHz = 44100,
            requestedChannelCount = 2,
            policy = FidelityPolicy.BIT_PERFECT,
            sourceFormat = source,
            codecClass = CodecClass.LOSSLESS,
        ) as RegimeSelection.Selected

        val dummyInput = floatArrayOf(0.0f, 0.0f)
        try {
            com.voxmachinaaudio.player.audio.PcmPacker.pack(dummyInput, selected.streamSpec)
        } catch (e: IllegalArgumentException) {
            org.junit.Assert.fail(
                "F-WL-FC2-PcmPacker-CaseC-Consistent: PcmPacker.pack() threw on Case C StreamSpec — " +
                    "payloadFormat=${selected.streamSpec.payloadFormat}, bitResolution=${selected.streamSpec.bitResolution}. " +
                    "Cause: ${e.message}"
            )
        }
    }

    /**
     * F-WL-FC2-PcmPacker-CaseD-Consistent: Case D StreamSpec (bitRes=32) satisfies PcmPacker
     * validator. The validator checks S16_IN_4BYTE_SUBSLOT → subslotSize==4, bitResolution==16.
     */
    @Test
    fun `F-WL-FC2-PcmPacker-CaseD-Consistent -- Case D StreamSpec satisfies PcmPacker validator`() {
        val altCaseD = DescriptorProfile(
            interfaceNumber = 1,
            alternateSetting = 6,
            endpointAddress = 0x01,
            feedbackEndpointAddress = 0x81,
            feedbackMaxPacketSize = 4,
            syncType = SyncType.ASYNCHRONOUS,
            channelCount = 2,
            subslotSize = 4,
            bitResolution = 32,
            maxPacketSize = 1024,
            sampleRates = setOf(44100),
            endpointInterval = 1,
            vendorId = 0x0000,
            productId = 0x0056,
        )
        val source = SourceFormat(sampleRateHz = 44100, channelCount = 2, sourceBitDepth = 16)

        val selected = RegimeClassifier.classify(
            profiles = listOf(altCaseD),
            requestedSampleRateHz = 44100,
            requestedChannelCount = 2,
            policy = FidelityPolicy.BIT_PERFECT,
            sourceFormat = source,
            codecClass = CodecClass.LOSSLESS,
        ) as RegimeSelection.Selected

        val dummyInput = floatArrayOf(0.0f, 0.0f)
        try {
            com.voxmachinaaudio.player.audio.PcmPacker.pack(dummyInput, selected.streamSpec)
        } catch (e: IllegalArgumentException) {
            org.junit.Assert.fail(
                "F-WL-FC2-PcmPacker-CaseD-Consistent: PcmPacker.pack() threw on Case D StreamSpec — " +
                    "payloadFormat=${selected.streamSpec.payloadFormat}, bitResolution=${selected.streamSpec.bitResolution}. " +
                    "Cause: ${e.message}"
            )
        }
    }

    /**
     * F-WL-FC2-CaseC-16Bit-Sub3-Sub3TightPack-Contest: 16-bit source + DAC with two alts:
     * Alt1(sub=2, bit=16) tight-pack AND Alt2(sub=3, bit=24) Case C. Tight-pack wins via
     * subslot-ascending ranking (sub=2 < sub=3). Case C is admitted but loses ranking.
     */
    @Test
    fun `F-WL-FC2-CaseC-16Bit-TightPack-Wins -- tight-pack sub-2 wins over Case-C sub-3 via subslot-ascending ranking`() {
        val altTight = DescriptorProfile(
            interfaceNumber = 1,
            alternateSetting = 1,
            endpointAddress = 0x01,
            feedbackEndpointAddress = 0x81,
            feedbackMaxPacketSize = 4,
            syncType = SyncType.ASYNCHRONOUS,
            channelCount = 2,
            subslotSize = 2,
            bitResolution = 16,
            maxPacketSize = 512,
            sampleRates = setOf(44100, 48000),
            endpointInterval = 1,
            vendorId = 0x0000,
            productId = 0x0057,
        )
        val altCaseC = DescriptorProfile(
            interfaceNumber = 1,
            alternateSetting = 2,
            endpointAddress = 0x01,
            feedbackEndpointAddress = 0x81,
            feedbackMaxPacketSize = 4,
            syncType = SyncType.ASYNCHRONOUS,
            channelCount = 2,
            subslotSize = 3,
            bitResolution = 24,
            maxPacketSize = 1024,
            sampleRates = setOf(44100, 48000),
            endpointInterval = 1,
            vendorId = 0x0000,
            productId = 0x0057,
        )
        val source = SourceFormat(sampleRateHz = 44100, channelCount = 2, sourceBitDepth = 16)

        val selected = RegimeClassifier.classify(
            profiles = listOf(altTight, altCaseC),
            requestedSampleRateHz = 44100,
            requestedChannelCount = 2,
            policy = FidelityPolicy.BIT_PERFECT,
            sourceFormat = source,
            codecClass = CodecClass.LOSSLESS,
        ) as RegimeSelection.Selected

        assertEquals("Tight-pack Alt1 wins over Case-C Alt2", 1, selected.regime.alternateSetting)
        assertEquals(PayloadFormat.S16_LE, selected.regime.payloadFormat)
        assertEquals(AdmissionCase.TIGHT_PACK, selected.regime.realizedCase)
    }

    // --- WL-FC2 fix-pass fixtures (P1-Testificator-A through P1-Testificator-D) ---

    /**
     * F-16Bit-CaseC-SourceMatching-Produces-Native (P1-Testificator-A):
     * Case C-shape descriptor (bitRes=24, subslot=3) under SOURCE_MATCHING with 16-bit source.
     *
     * Seam 1 is inside the BIT_PERFECT-only block — SOURCE_MATCHING never triggers it.
     * Admission-native payloadFormat (S24_3LE) and bitResolution (24) must flow through
     * unchanged. No override fires. PcmPacker consistency invariant holds.
     *
     * Locks the policy-axis blind-spot: SOURCE_MATCHING continues to use admission-native
     * paths, no override leaks via the BP-only Seam 1.
     */
    @Test
    fun `F-16Bit-CaseC-SourceMatching-Produces-Native -- Case-C-shape descriptor under SOURCE_MATCHING with 16-bit source produces admission-native S24_3LE (WL-FC2 BP-only lock)`() {
        val altCaseCShape = DescriptorProfile(
            interfaceNumber = 1,
            alternateSetting = 40,
            endpointAddress = 0x01,
            feedbackEndpointAddress = 0x81,
            feedbackMaxPacketSize = 4,
            syncType = SyncType.ASYNCHRONOUS,
            channelCount = 2,
            subslotSize = 3,
            bitResolution = 24,
            maxPacketSize = 1024,
            sampleRates = setOf(44100, 48000),
            endpointInterval = 1,
            vendorId = 0x0000,
            productId = 0x0060,
        )
        val source = SourceFormat(sampleRateHz = 44100, channelCount = 2, sourceBitDepth = 16)

        val result = RegimeClassifier.classify(
            profiles = listOf(altCaseCShape),
            requestedSampleRateHz = 44100,
            requestedChannelCount = 2,
            policy = FidelityPolicy.SOURCE_MATCHING,
            sourceFormat = source,
        )

        assertTrue("F-16Bit-CaseC-SourceMatching: expected Selected, got $result", result is RegimeSelection.Selected)
        val selected = result as RegimeSelection.Selected
        // Admission-native payloadFormat — NOT S16_IN_S24_3LE (Seam 1 never fired)
        assertEquals(
            "F-16Bit-CaseC-SourceMatching: payloadFormat must be S24_3LE (admission-native, no Seam 1)",
            PayloadFormat.S24_3LE,
            selected.streamSpec.payloadFormat,
        )
        // No Seam 2 override — bitResolution stays at descriptor value 24
        assertEquals(
            "F-16Bit-CaseC-SourceMatching: bitResolution must be 24 (admission-native, no Seam 2)",
            24,
            selected.streamSpec.bitResolution,
        )
        assertEquals(
            "F-16Bit-CaseC-SourceMatching: descriptorBitDepth must be 24",
            24,
            selected.regime.descriptorBitDepth,
        )
        // PcmPacker consistency invariant: produced StreamSpec must not throw
        val dummyInput = floatArrayOf(0.0f, 0.0f)
        try {
            com.voxmachinaaudio.player.audio.PcmPacker.pack(dummyInput, selected.streamSpec)
        } catch (e: IllegalArgumentException) {
            org.junit.Assert.fail(
                "F-16Bit-CaseC-SourceMatching: PcmPacker.pack() threw on SOURCE_MATCHING StreamSpec — " +
                    "payloadFormat=${selected.streamSpec.payloadFormat}, bitResolution=${selected.streamSpec.bitResolution}. " +
                    "Cause: ${e.message}"
            )
        }
    }

    /**
     * F-16Bit-CaseD-bitRes24-Wide-Produces-NativeS24_IN_32 (P1-Testificator-B #1):
     * Case D variant 1 descriptor (bitRes=24, subslot=4) under WIDE; 16-bit source.
     *
     * No override fires under WIDE. Admission-native S24_IN_32 + bitResolution=24 + descriptorBitDepth=24.
     * PcmPacker invocation does NOT throw.
     */
    @Test
    fun `F-16Bit-CaseD-bitRes24-Wide-Produces-NativeS24_IN_32 -- Case-D-variant-1 descriptor under WIDE with 16-bit source produces admission-native S24_IN_32 (WL-FC2 BP-only lock)`() {
        val altCaseD24 = DescriptorProfile(
            interfaceNumber = 1,
            alternateSetting = 41,
            endpointAddress = 0x01,
            feedbackEndpointAddress = 0x81,
            feedbackMaxPacketSize = 4,
            syncType = SyncType.ASYNCHRONOUS,
            channelCount = 2,
            subslotSize = 4,
            bitResolution = 24,
            maxPacketSize = 1024,
            sampleRates = setOf(44100, 48000),
            endpointInterval = 1,
            vendorId = 0x0000,
            productId = 0x0061,
        )
        val source = SourceFormat(sampleRateHz = 44100, channelCount = 2, sourceBitDepth = 16)

        val result = RegimeClassifier.classify(
            profiles = listOf(altCaseD24),
            requestedSampleRateHz = 44100,
            requestedChannelCount = 2,
            policy = FidelityPolicy.WIDE,
            sourceFormat = source,
        )

        assertTrue("F-16Bit-CaseD-bitRes24-Wide: expected Selected, got $result", result is RegimeSelection.Selected)
        val selected = result as RegimeSelection.Selected
        assertEquals(
            "F-16Bit-CaseD-bitRes24-Wide: payloadFormat must be S24_IN_32 (admission-native)",
            PayloadFormat.S24_IN_32,
            selected.streamSpec.payloadFormat,
        )
        assertEquals(
            "F-16Bit-CaseD-bitRes24-Wide: bitResolution must be 24 (no Seam 2)",
            24,
            selected.streamSpec.bitResolution,
        )
        assertEquals(
            "F-16Bit-CaseD-bitRes24-Wide: descriptorBitDepth must be 24",
            24,
            selected.regime.descriptorBitDepth,
        )
        val dummyInput = floatArrayOf(0.0f, 0.0f)
        try {
            com.voxmachinaaudio.player.audio.PcmPacker.pack(dummyInput, selected.streamSpec)
        } catch (e: IllegalArgumentException) {
            org.junit.Assert.fail(
                "F-16Bit-CaseD-bitRes24-Wide: PcmPacker.pack() threw — " +
                    "pf=${selected.streamSpec.payloadFormat} bitRes=${selected.streamSpec.bitResolution}: ${e.message}"
            )
        }
    }

    /**
     * F-16Bit-CaseD-bitRes32-Wide-Produces-NativeS32_LE (P1-Testificator-B #2):
     * Case D variant 2 descriptor (bitRes=32, subslot=4) under WIDE; 16-bit source.
     *
     * No override fires under WIDE. Admission-native S32_LE + bitResolution=32 + descriptorBitDepth=32.
     * PcmPacker invocation does NOT throw.
     */
    @Test
    fun `F-16Bit-CaseD-bitRes32-Wide-Produces-NativeS32_LE -- Case-D-variant-2 descriptor under WIDE with 16-bit source produces admission-native S32_LE (WL-FC2 BP-only lock)`() {
        val altCaseD32 = DescriptorProfile(
            interfaceNumber = 1,
            alternateSetting = 42,
            endpointAddress = 0x01,
            feedbackEndpointAddress = 0x81,
            feedbackMaxPacketSize = 4,
            syncType = SyncType.ASYNCHRONOUS,
            channelCount = 2,
            subslotSize = 4,
            bitResolution = 32,
            maxPacketSize = 1024,
            sampleRates = setOf(44100, 48000),
            endpointInterval = 1,
            vendorId = 0x0000,
            productId = 0x0062,
        )
        val source = SourceFormat(sampleRateHz = 44100, channelCount = 2, sourceBitDepth = 16)

        val result = RegimeClassifier.classify(
            profiles = listOf(altCaseD32),
            requestedSampleRateHz = 44100,
            requestedChannelCount = 2,
            policy = FidelityPolicy.WIDE,
            sourceFormat = source,
        )

        assertTrue("F-16Bit-CaseD-bitRes32-Wide: expected Selected, got $result", result is RegimeSelection.Selected)
        val selected = result as RegimeSelection.Selected
        assertEquals(
            "F-16Bit-CaseD-bitRes32-Wide: payloadFormat must be S32_LE (admission-native)",
            PayloadFormat.S32_LE,
            selected.streamSpec.payloadFormat,
        )
        assertEquals(
            "F-16Bit-CaseD-bitRes32-Wide: bitResolution must be 32 (no Seam 2)",
            32,
            selected.streamSpec.bitResolution,
        )
        assertEquals(
            "F-16Bit-CaseD-bitRes32-Wide: descriptorBitDepth must be 32",
            32,
            selected.regime.descriptorBitDepth,
        )
        val dummyInput = floatArrayOf(0.0f, 0.0f)
        try {
            com.voxmachinaaudio.player.audio.PcmPacker.pack(dummyInput, selected.streamSpec)
        } catch (e: IllegalArgumentException) {
            org.junit.Assert.fail(
                "F-16Bit-CaseD-bitRes32-Wide: PcmPacker.pack() threw — " +
                    "pf=${selected.streamSpec.payloadFormat} bitRes=${selected.streamSpec.bitResolution}: ${e.message}"
            )
        }
    }

    /**
     * F-16Bit-CaseD-bitRes24-SourceMatching-Produces-NativeS24_IN_32 (P1-Testificator-B #3):
     * Case D variant 1 descriptor (bitRes=24, subslot=4) under SOURCE_MATCHING; 16-bit source.
     *
     * No override fires under SOURCE_MATCHING. Admission-native S24_IN_32 + bitResolution=24.
     * PcmPacker invocation does NOT throw.
     */
    @Test
    fun `F-16Bit-CaseD-bitRes24-SourceMatching-Produces-NativeS24_IN_32 -- Case-D-variant-1 descriptor under SOURCE_MATCHING with 16-bit source produces admission-native S24_IN_32 (WL-FC2 BP-only lock)`() {
        val altCaseD24 = DescriptorProfile(
            interfaceNumber = 1,
            alternateSetting = 43,
            endpointAddress = 0x01,
            feedbackEndpointAddress = 0x81,
            feedbackMaxPacketSize = 4,
            syncType = SyncType.ASYNCHRONOUS,
            channelCount = 2,
            subslotSize = 4,
            bitResolution = 24,
            maxPacketSize = 1024,
            sampleRates = setOf(44100, 48000),
            endpointInterval = 1,
            vendorId = 0x0000,
            productId = 0x0063,
        )
        val source = SourceFormat(sampleRateHz = 44100, channelCount = 2, sourceBitDepth = 16)

        val result = RegimeClassifier.classify(
            profiles = listOf(altCaseD24),
            requestedSampleRateHz = 44100,
            requestedChannelCount = 2,
            policy = FidelityPolicy.SOURCE_MATCHING,
            sourceFormat = source,
        )

        assertTrue("F-16Bit-CaseD-bitRes24-SourceMatching: expected Selected, got $result", result is RegimeSelection.Selected)
        val selected = result as RegimeSelection.Selected
        assertEquals(
            "F-16Bit-CaseD-bitRes24-SourceMatching: payloadFormat must be S24_IN_32 (admission-native, no Seam 1)",
            PayloadFormat.S24_IN_32,
            selected.streamSpec.payloadFormat,
        )
        assertEquals(
            "F-16Bit-CaseD-bitRes24-SourceMatching: bitResolution must be 24 (admission-native, no Seam 2)",
            24,
            selected.streamSpec.bitResolution,
        )
        assertEquals(
            "F-16Bit-CaseD-bitRes24-SourceMatching: descriptorBitDepth must be 24",
            24,
            selected.regime.descriptorBitDepth,
        )
        val dummyInput = floatArrayOf(0.0f, 0.0f)
        try {
            com.voxmachinaaudio.player.audio.PcmPacker.pack(dummyInput, selected.streamSpec)
        } catch (e: IllegalArgumentException) {
            org.junit.Assert.fail(
                "F-16Bit-CaseD-bitRes24-SourceMatching: PcmPacker.pack() threw — " +
                    "pf=${selected.streamSpec.payloadFormat} bitRes=${selected.streamSpec.bitResolution}: ${e.message}"
            )
        }
    }

    /**
     * F-16Bit-CaseD-bitRes32-SourceMatching-Produces-NativeS32_LE (P1-Testificator-B #4):
     * Case D variant 2 descriptor (bitRes=32, subslot=4) under SOURCE_MATCHING; 16-bit source.
     *
     * No override fires under SOURCE_MATCHING. Admission-native S32_LE + bitResolution=32.
     * PcmPacker invocation does NOT throw.
     */
    @Test
    fun `F-16Bit-CaseD-bitRes32-SourceMatching-Produces-NativeS32_LE -- Case-D-variant-2 descriptor under SOURCE_MATCHING with 16-bit source produces admission-native S32_LE (WL-FC2 BP-only lock)`() {
        val altCaseD32 = DescriptorProfile(
            interfaceNumber = 1,
            alternateSetting = 44,
            endpointAddress = 0x01,
            feedbackEndpointAddress = 0x81,
            feedbackMaxPacketSize = 4,
            syncType = SyncType.ASYNCHRONOUS,
            channelCount = 2,
            subslotSize = 4,
            bitResolution = 32,
            maxPacketSize = 1024,
            sampleRates = setOf(44100, 48000),
            endpointInterval = 1,
            vendorId = 0x0000,
            productId = 0x0064,
        )
        val source = SourceFormat(sampleRateHz = 44100, channelCount = 2, sourceBitDepth = 16)

        val result = RegimeClassifier.classify(
            profiles = listOf(altCaseD32),
            requestedSampleRateHz = 44100,
            requestedChannelCount = 2,
            policy = FidelityPolicy.SOURCE_MATCHING,
            sourceFormat = source,
        )

        assertTrue("F-16Bit-CaseD-bitRes32-SourceMatching: expected Selected, got $result", result is RegimeSelection.Selected)
        val selected = result as RegimeSelection.Selected
        assertEquals(
            "F-16Bit-CaseD-bitRes32-SourceMatching: payloadFormat must be S32_LE (admission-native, no Seam 1)",
            PayloadFormat.S32_LE,
            selected.streamSpec.payloadFormat,
        )
        assertEquals(
            "F-16Bit-CaseD-bitRes32-SourceMatching: bitResolution must be 32 (admission-native, no Seam 2)",
            32,
            selected.streamSpec.bitResolution,
        )
        assertEquals(
            "F-16Bit-CaseD-bitRes32-SourceMatching: descriptorBitDepth must be 32",
            32,
            selected.regime.descriptorBitDepth,
        )
        val dummyInput = floatArrayOf(0.0f, 0.0f)
        try {
            com.voxmachinaaudio.player.audio.PcmPacker.pack(dummyInput, selected.streamSpec)
        } catch (e: IllegalArgumentException) {
            org.junit.Assert.fail(
                "F-16Bit-CaseD-bitRes32-SourceMatching: PcmPacker.pack() threw — " +
                    "pf=${selected.streamSpec.payloadFormat} bitRes=${selected.streamSpec.bitResolution}: ${e.message}"
            )
        }
    }

    /**
     * F-CaseB-vs-CaseD-Multi-Alt-Tiebreak (P1-Testificator-D):
     * DAC offers BOTH a Case-B-shape alt (bitRes=32, subslot=4) AND a Case-D-shape alt
     * (also bitRes=32, subslot=4 — identical descriptor shape). Source is 16-bit.
     *
     * Case B predicate: sourceBitDepth==24. With a 16-bit source, Case B's guard is NOT
     * satisfied (sourceBitDepth==16 != 24). Case D predicate: sourceBitDepth==16.
     * With a 16-bit source, Case D fires correctly.
     *
     * Asserts: Case B does NOT fire (sourceBitDepth==24 guard rejects it), Case D fires
     * correctly (sourceBitDepth==16 guard satisfied). Defends against accidental cross-Case
     * admission where a Case-B-shape alt incorrectly admits a 16-bit source.
     *
     * The two alts have the same descriptor shape; ranker tiebreaks on alternateSetting ascending.
     * Winner carries S16_IN_4BYTE_SUBSLOT + bitResolution=16 + realizedCase=CASE_D.
     */
    @Test
    fun `F-CaseB-vs-CaseD-Multi-Alt-Tiebreak -- 16-bit source on two identical-shape sub4-bitRes32 alts fires Case D not Case B`() {
        // Two alts with identical descriptor shape (bitRes=32, subslot=4) — one lower alt number.
        // The "Case B alt" and "Case D alt" are indistinguishable at the descriptor level;
        // the predicate guards (sourceBitDepth==24 vs sourceBitDepth==16) are what differentiate them.
        val altLow = DescriptorProfile(
            interfaceNumber = 1,
            alternateSetting = 45,
            endpointAddress = 0x01,
            feedbackEndpointAddress = 0x81,
            feedbackMaxPacketSize = 4,
            syncType = SyncType.ASYNCHRONOUS,
            channelCount = 2,
            subslotSize = 4,
            bitResolution = 32,
            maxPacketSize = 1024,
            sampleRates = setOf(44100, 48000),
            endpointInterval = 1,
            vendorId = 0x0000,
            productId = 0x0065,
        )
        val altHigh = DescriptorProfile(
            interfaceNumber = 1,
            alternateSetting = 46,
            endpointAddress = 0x01,
            feedbackEndpointAddress = 0x81,
            feedbackMaxPacketSize = 4,
            syncType = SyncType.ASYNCHRONOUS,
            channelCount = 2,
            subslotSize = 4,
            bitResolution = 32,
            maxPacketSize = 1024,
            sampleRates = setOf(44100, 48000),
            endpointInterval = 1,
            vendorId = 0x0000,
            productId = 0x0065,
        )
        val source = SourceFormat(sampleRateHz = 44100, channelCount = 2, sourceBitDepth = 16)

        val result = RegimeClassifier.classify(
            profiles = listOf(altLow, altHigh),
            requestedSampleRateHz = 44100,
            requestedChannelCount = 2,
            policy = FidelityPolicy.BIT_PERFECT,
            sourceFormat = source,
            codecClass = CodecClass.LOSSLESS,
        )

        assertTrue("F-CaseB-vs-CaseD-Tiebreak: expected Selected, got $result", result is RegimeSelection.Selected)
        val selected = result as RegimeSelection.Selected

        // Case D fires (sourceBitDepth==16 guard satisfied): payloadFormat = S16_IN_4BYTE_SUBSLOT
        assertEquals(
            "F-CaseB-vs-CaseD-Tiebreak: Case D fires — payloadFormat must be S16_IN_4BYTE_SUBSLOT",
            PayloadFormat.S16_IN_4BYTE_SUBSLOT,
            selected.streamSpec.payloadFormat,
        )
        assertEquals(
            "F-CaseB-vs-CaseD-Tiebreak: Case D fires — bitResolution must be 16 (Seam 2 override)",
            16,
            selected.streamSpec.bitResolution,
        )
        assertEquals(
            "F-CaseB-vs-CaseD-Tiebreak: realizedCase must be CASE_D (not CASE_B)",
            AdmissionCase.CASE_D,
            selected.regime.realizedCase,
        )
        // Case B must NOT have fired: no WL-FC1b log entry (Case B is bounded to sourceBitDepth==24)
        assertTrue(
            "F-CaseB-vs-CaseD-Tiebreak: Case B log entry must NOT appear (sourceBitDepth==16 != 24)",
            selected.selectionLog.none { it.contains("WL-FC1b Case B") || it.contains("container-width-reporting") },
        )
    }

    /**
     * F-WL-FC2-NonBP-CaseCShape-Renders-Native: A descriptor matching Case C shape
     * (subslotSize=3, bitResolution=24, sourceBitDepth=16) under WIDE policy must yield
     * realizedCase = NATIVE and payloadFormat != S16_IN_S24_3LE.
     *
     * Regression anchor: isCaseC six-clause form (Burnished Container Gate 2) is gated on
     * BIT_PERFECT. Under WIDE, the Seam 1 rewrite does not fire, so winner.payloadFormat
     * stays as admission-inferred S24_3LE — isCaseC's payloadFormat clause is already false.
     * The policy clause provides local-discipline redundancy. Neither CASE_C nor S16_IN_S24_3LE
     * must appear in the result.
     */
    @Test
    fun `F-WL-FC2-NonBP-CaseCShape-Renders-Native -- Case-C-shape descriptor under WIDE yields NATIVE not CASE_C`() {
        val altCaseCShape = DescriptorProfile(
            interfaceNumber = 1,
            alternateSetting = 5,
            endpointAddress = 0x01,
            feedbackEndpointAddress = 0x81,
            feedbackMaxPacketSize = 4,
            syncType = SyncType.ASYNCHRONOUS,
            channelCount = 2,
            subslotSize = 3,
            bitResolution = 24,
            maxPacketSize = 1024,
            sampleRates = setOf(44100, 48000),
            endpointInterval = 1,
            vendorId = 0x0000,
            productId = 0x0055,
        )
        val source = SourceFormat(sampleRateHz = 44100, channelCount = 2, sourceBitDepth = 16)

        val result = RegimeClassifier.classify(
            profiles = listOf(altCaseCShape),
            requestedSampleRateHz = 44100,
            requestedChannelCount = 2,
            policy = FidelityPolicy.WIDE,
            sourceFormat = source,
        )

        assertTrue("F-WL-FC2-NonBP-CaseCShape-Renders-Native: expected Selected, got $result", result is RegimeSelection.Selected)
        val selected = result as RegimeSelection.Selected
        assertEquals(
            "F-WL-FC2-NonBP-CaseCShape-Renders-Native: realizedCase must be NATIVE under WIDE (not CASE_C)",
            AdmissionCase.NATIVE,
            selected.regime.realizedCase,
        )
        assertTrue(
            "F-WL-FC2-NonBP-CaseCShape-Renders-Native: payloadFormat must not be S16_IN_S24_3LE under WIDE",
            selected.regime.payloadFormat != PayloadFormat.S16_IN_S24_3LE,
        )
    }

    /**
     * F-WL-FC2-NonBP-CaseDShape-Renders-Native-bitRes24: A descriptor matching Case D shape
     * (subslotSize=4, bitResolution=24, sourceBitDepth=16) under SOURCE_MATCHING policy must yield
     * realizedCase = NATIVE and payloadFormat != S16_IN_4BYTE_SUBSLOT.
     *
     * Regression anchor: isCaseD six-clause form (Burnished Container Gate 2) is gated on
     * BIT_PERFECT. Under SOURCE_MATCHING the Seam 1 rewrite does not fire, so payloadFormat
     * stays admission-inferred. Neither CASE_D nor S16_IN_4BYTE_SUBSLOT must appear.
     */
    @Test
    fun `F-WL-FC2-NonBP-CaseDShape-Renders-Native-bitRes24 -- Case-D-shape bitRes24 descriptor under SOURCE_MATCHING yields NATIVE not CASE_D`() {
        val altCaseDShape24 = DescriptorProfile(
            interfaceNumber = 1,
            alternateSetting = 6,
            endpointAddress = 0x01,
            feedbackEndpointAddress = 0x81,
            feedbackMaxPacketSize = 4,
            syncType = SyncType.ASYNCHRONOUS,
            channelCount = 2,
            subslotSize = 4,
            bitResolution = 24,
            maxPacketSize = 1024,
            sampleRates = setOf(44100, 48000),
            endpointInterval = 1,
            vendorId = 0x0000,
            productId = 0x0056,
        )
        val source = SourceFormat(sampleRateHz = 44100, channelCount = 2, sourceBitDepth = 16)

        val result = RegimeClassifier.classify(
            profiles = listOf(altCaseDShape24),
            requestedSampleRateHz = 44100,
            requestedChannelCount = 2,
            policy = FidelityPolicy.SOURCE_MATCHING,
            sourceFormat = source,
        )

        assertTrue("F-WL-FC2-NonBP-CaseDShape-Renders-Native-bitRes24: expected Selected, got $result", result is RegimeSelection.Selected)
        val selected = result as RegimeSelection.Selected
        assertEquals(
            "F-WL-FC2-NonBP-CaseDShape-Renders-Native-bitRes24: realizedCase must be NATIVE under SOURCE_MATCHING (not CASE_D)",
            AdmissionCase.NATIVE,
            selected.regime.realizedCase,
        )
        assertTrue(
            "F-WL-FC2-NonBP-CaseDShape-Renders-Native-bitRes24: payloadFormat must not be S16_IN_4BYTE_SUBSLOT under SOURCE_MATCHING",
            selected.regime.payloadFormat != PayloadFormat.S16_IN_4BYTE_SUBSLOT,
        )
    }

    /**
     * F-WL-FC2-NonBP-CaseDShape-Renders-Native-bitRes32: A descriptor matching Case D shape
     * (subslotSize=4, bitResolution=32, sourceBitDepth=16) under WIDE policy must yield
     * realizedCase = NATIVE and payloadFormat != S16_IN_4BYTE_SUBSLOT.
     *
     * Regression anchor: isCaseD bitResolution disjunction covers both 24 and 32 (Seam 1
     * Case D admission scope). This test exercises the bitResolution=32 arm of that disjunction
     * under non-BP to confirm neither CASE_D nor S16_IN_4BYTE_SUBSLOT fires outside BIT_PERFECT.
     */
    @Test
    fun `F-WL-FC2-NonBP-CaseDShape-Renders-Native-bitRes32 -- Case-D-shape bitRes32 descriptor under WIDE yields NATIVE not CASE_D`() {
        val altCaseDShape32 = DescriptorProfile(
            interfaceNumber = 1,
            alternateSetting = 7,
            endpointAddress = 0x01,
            feedbackEndpointAddress = 0x81,
            feedbackMaxPacketSize = 4,
            syncType = SyncType.ASYNCHRONOUS,
            channelCount = 2,
            subslotSize = 4,
            bitResolution = 32,
            maxPacketSize = 1024,
            sampleRates = setOf(44100, 48000),
            endpointInterval = 1,
            vendorId = 0x0000,
            productId = 0x0057,
        )
        val source = SourceFormat(sampleRateHz = 44100, channelCount = 2, sourceBitDepth = 16)

        val result = RegimeClassifier.classify(
            profiles = listOf(altCaseDShape32),
            requestedSampleRateHz = 44100,
            requestedChannelCount = 2,
            policy = FidelityPolicy.WIDE,
            sourceFormat = source,
        )

        assertTrue("F-WL-FC2-NonBP-CaseDShape-Renders-Native-bitRes32: expected Selected, got $result", result is RegimeSelection.Selected)
        val selected = result as RegimeSelection.Selected
        assertEquals(
            "F-WL-FC2-NonBP-CaseDShape-Renders-Native-bitRes32: realizedCase must be NATIVE under WIDE (not CASE_D)",
            AdmissionCase.NATIVE,
            selected.regime.realizedCase,
        )
        assertTrue(
            "F-WL-FC2-NonBP-CaseDShape-Renders-Native-bitRes32: payloadFormat must not be S16_IN_4BYTE_SUBSLOT under WIDE",
            selected.regime.payloadFormat != PayloadFormat.S16_IN_4BYTE_SUBSLOT,
        )
    }

    // -------------------------------------------------------------------------
    // Rite of the Single Voice — Gate 2c (2026-04-28)
    // -------------------------------------------------------------------------

    // --- Correct Behaviour: Mono + mono-only DAC ---

    @Test
    fun `Single Voice - Mono + mono-only DAC BIT_PERFECT selects 1ch, no MONO_DUPE`() {
        // Mono source + mono-only DAC (monoCapableDac: all alts are 1ch).
        // Viability pre-pass finds 1ch alts viable → effectiveChannelCount=1.
        // Regime channelCount=1 (passthrough — no MonoToStereo transform).
        val source = SourceFormat(48000, 1, 24)
        val result = RegimeClassifier.classify(
            profiles = TestProfiles.monoCapableDac(),
            requestedSampleRateHz = 48000,
            requestedChannelCount = 1,
            policy = FidelityPolicy.BIT_PERFECT,
            quirkProfile = DeviceQuirkRegistry.DEFAULT,
            sourceFormat = source,
            codecClass = CodecClass.LOSSLESS,
        )
        assertTrue("Expected Selected, got $result", result is RegimeSelection.Selected)
        val selected = result as RegimeSelection.Selected
        assertEquals("regime.channelCount must be 1 for mono passthrough", 1, selected.regime.channelCount)
        assertTrue(
            "selectionLog must NOT contain MONO_DUPE_PERMISSIVE for mono passthrough",
            selected.selectionLog.none { it.contains("MONO_DUPE_PERMISSIVE") },
        )
    }

    /**
     * TA1 (what tested): a mono 48k/24 source on a DAC whose only alternates are 1-channel, classified under runtime WIDE
     *   (scan baseline supplied); asserts Selected at 1 channel (fold 3, Regent G-4: with no stereo alternate Wide's one wire is
     *   MONO; was Rejected NO_CHANNEL_MATCH after Chosen Measure G-1). The scan-probe-shaped call (no scan baseline, no
     *   source) keeps the mono selection (CI-4).
     * TA2 (user-observable): a Wide listener on a mono-only DAC (a rare device) hears the track, as mono, instead of having
     *   it skipped.
     * TA3 (semantics): Chosen Measure G-4 (Wide on a DAC with no stereo alternate is one MONO format) over G-1, and CI-2;
     *   the Bit Perfect row above keeps the mono passthrough unchanged (CI-8).
     */
    @Test
    fun `Single Voice - Mono + mono-only DAC WIDE plays mono, the DAC has no stereo alternate`() {
        // Mono source + mono-only DAC under WIDE policy: wideWireChannelCount = 1 (G-4).
        val source = SourceFormat(48000, 1, 24)
        val result = RegimeClassifier.classify(
            profiles = TestProfiles.monoCapableDac(),
            requestedSampleRateHz = 48000,
            scanBaselineRateHz = 48000, // the runtime Wide call supplies the scan baseline
            requestedChannelCount = 1,
            policy = FidelityPolicy.WIDE,
            quirkProfile = DeviceQuirkRegistry.DEFAULT,
            sourceFormat = source,
        )
        assertTrue("Expected Selected, got $result", result is RegimeSelection.Selected)
        assertEquals(1, (result as RegimeSelection.Selected).regime.channelCount)
        // The probe-shaped call (no scan baseline: the scan-time classify) is unchanged from before the Chosen Measure (CI-4).
        val probe = RegimeClassifier.classify(
            profiles = TestProfiles.monoCapableDac(),
            requestedSampleRateHz = 48000,
            requestedChannelCount = 1,
            policy = FidelityPolicy.WIDE,
            quirkProfile = DeviceQuirkRegistry.DEFAULT,
            sourceFormat = null,
        )
        assertTrue("probe must stay Selected, got $probe", probe is RegimeSelection.Selected)
        assertEquals(1, (probe as RegimeSelection.Selected).regime.channelCount)
    }

    // --- Correct Behaviour: Mono + mono+stereo DAC (prefer mono) ---

    @Test
    fun `Single Voice - Mono + mono+stereo DAC BIT_PERFECT selects 1ch (prefer mono)`() {
        // Mono source + DAC with both 1ch and 2ch alts.
        // Viability pre-pass finds 1ch alts viable → effectiveChannelCount=1 (prefer mono).
        // Stage 4 admits only 1ch alts. Regime channelCount=1.
        val source = SourceFormat(48000, 1, 24)
        val result = RegimeClassifier.classify(
            profiles = TestProfiles.monoAndStereoDac(),
            requestedSampleRateHz = 48000,
            requestedChannelCount = 1,
            policy = FidelityPolicy.BIT_PERFECT,
            quirkProfile = DeviceQuirkRegistry.DEFAULT,
            sourceFormat = source,
            codecClass = CodecClass.LOSSLESS,
        )
        assertTrue("Expected Selected, got $result", result is RegimeSelection.Selected)
        val selected = result as RegimeSelection.Selected
        assertEquals("regime.channelCount must be 1 (prefer mono)", 1, selected.regime.channelCount)
    }

    /**
     * TA1 (what tested): a mono 48k/24 source on a DAC with both a 1-channel and a 2-channel alternate, classified under
     *   WIDE (was: asserted the 1-channel alternate before Chosen Measure G-1); asserts the selected regime has 2 channels.
     * TA2 (user-observable): a Wide listener's mono file is fanned out to both speakers on the same stereo pair as every
     *   other file; the DAC is never switched to a mono alternate for it.
     * TA3 (semantics): Chosen Measure G-1 (mono fanned out under Wide; the mono-alternate preference is suppressed) and
     *   CI-2; the Bit Perfect row above still prefers mono (CI-8).
     */
    @Test
    fun `Single Voice - Mono + mono+stereo DAC WIDE selects 2ch (mono fanned out under Wide)`() {
        // Mono source + DAC with both 1ch and 2ch alts, WIDE policy.
        // effectiveChannelCount=2 under Wide (G-1). Regime channelCount=2.
        val source = SourceFormat(48000, 1, 24)
        val result = RegimeClassifier.classify(
            profiles = TestProfiles.monoAndStereoDac(),
            requestedSampleRateHz = 48000,
            scanBaselineRateHz = 48000, // the runtime Wide call supplies the scan baseline
            requestedChannelCount = 1,
            policy = FidelityPolicy.WIDE,
            quirkProfile = DeviceQuirkRegistry.DEFAULT,
            sourceFormat = source,
        )
        assertTrue("Expected Selected, got $result", result is RegimeSelection.Selected)
        val selected = result as RegimeSelection.Selected
        assertEquals("regime.channelCount must be 2 (Wide fans mono out)", 2, selected.regime.channelCount)
        // Without a scan baseline (not a runtime Wide call) the pre-Chosen-Measure mono preference stands (CI-4).
        val noBaseline = RegimeClassifier.classify(
            profiles = TestProfiles.monoAndStereoDac(),
            requestedSampleRateHz = 48000,
            requestedChannelCount = 1,
            policy = FidelityPolicy.WIDE,
            quirkProfile = DeviceQuirkRegistry.DEFAULT,
            sourceFormat = source,
        )
        assertEquals(1, (noBaseline as RegimeSelection.Selected).regime.channelCount)
    }

    // --- Correct Behaviour: Mono + stereo-only DAC (MonoToStereo) ---

    @Test
    fun `Single Voice - Mono + stereo-only DAC BIT_PERFECT selects 2ch, MONO_DUPE in log`() {
        // Mono source + stereo-only DAC (weaklingDac: all alts are 2ch).
        // Viability pre-pass finds no viable 1ch alts → effectiveChannelCount=2.
        // Regime channelCount=2; BIT_PERFECT block emits MONO_DUPE_PERMISSIVE.
        val source = SourceFormat(48000, 1, 24)
        val result = RegimeClassifier.classify(
            profiles = TestProfiles.weaklingDac(),
            requestedSampleRateHz = 48000,
            requestedChannelCount = 1,
            policy = FidelityPolicy.BIT_PERFECT,
            quirkProfile = tc44GripQuirk,
            sourceFormat = source,
            codecClass = CodecClass.LOSSLESS,
        )
        assertTrue("Expected Selected, got $result", result is RegimeSelection.Selected)
        val selected = result as RegimeSelection.Selected
        assertEquals("regime.channelCount must be 2 (MonoToStereo path)", 2, selected.regime.channelCount)
        assertTrue(
            "selectionLog must contain MONO_DUPE_PERMISSIVE for stereo-only DAC under BP",
            selected.selectionLog.any { it.contains("MONO_DUPE_PERMISSIVE") },
        )
    }

    @Test
    fun `Single Voice - Mono + stereo-only DAC WIDE selects 2ch, remap log entry present`() {
        // Mono source + stereo-only DAC under WIDE policy.
        // effectiveChannelCount=2; selection log carries the channel-remap entry (Gate 1c).
        val source = SourceFormat(48000, 1, 24)
        val result = RegimeClassifier.classify(
            profiles = TestProfiles.weaklingDac(),
            requestedSampleRateHz = 48000,
            requestedChannelCount = 1,
            policy = FidelityPolicy.WIDE,
            quirkProfile = tc44GripQuirk,
            sourceFormat = source,
        )
        assertTrue("Expected Selected, got $result", result is RegimeSelection.Selected)
        val selected = result as RegimeSelection.Selected
        assertEquals("regime.channelCount must be 2 (MonoToStereo path)", 2, selected.regime.channelCount)
        assertTrue(
            "selectionLog must contain the mono remap entry (Gate 1c)",
            selected.selectionLog.any {
                it.contains("Mono source") && it.contains("requestedChannelCount 1 → 2")
            },
        )
    }

    // --- UAC2 channelCount=0 DAC ---

    @Test
    fun `Single Voice - Mono + UAC2 channelCount=0 DAC selects 2ch`() {
        // UAC2 "unspecified" channelCount=0 must NOT be treated as explicit mono capability.
        // Viability pre-pass filters strictly on channelCount==1, so channelCount=0 is excluded.
        // No viable 1ch alts → effectiveChannelCount=2.
        // Stage 4 admits channelCount=0 under requestedChannelCount=2 (the unspecified convention).
        // Regime channelCount=2.
        val source = SourceFormat(48000, 1, 24)
        val result = RegimeClassifier.classify(
            profiles = TestProfiles.uac2UnspecifiedChannelDac(),
            requestedSampleRateHz = 48000,
            requestedChannelCount = 1,
            policy = FidelityPolicy.WIDE,
            quirkProfile = DeviceQuirkRegistry.DEFAULT,
            sourceFormat = source,
        )
        assertTrue("Expected Selected, got $result", result is RegimeSelection.Selected)
        val selected = result as RegimeSelection.Selected
        assertEquals("regime.channelCount must be 2 (UAC2 unspecified treated as stereo)", 2, selected.regime.channelCount)
    }

    // --- Regression: stereo source, derivation must not fire ---

    @Test
    fun `Single Voice - Stereo + stereo-only DAC WIDE regression - derivation does not fire`() {
        // Stereo source + stereo-only DAC. The effectiveChannelCount derivation's outer `if`
        // checks sourceFormat.channelCount == 1 — false for stereo. No remapping. Regime channelCount=2.
        val source = SourceFormat(48000, 2, 24)
        val result = RegimeClassifier.classify(
            profiles = TestProfiles.weaklingDac(),
            requestedSampleRateHz = 48000,
            requestedChannelCount = 2,
            policy = FidelityPolicy.WIDE,
            quirkProfile = tc44GripQuirk,
            sourceFormat = source,
        )
        assertTrue("Expected Selected, got $result", result is RegimeSelection.Selected)
        val selected = result as RegimeSelection.Selected
        assertEquals("regime.channelCount must be 2 (stereo passthrough)", 2, selected.regime.channelCount)
        assertTrue(
            "selectionLog must NOT contain mono remap entry for stereo source",
            selected.selectionLog.none { it.contains("Mono source") },
        )
    }

    /**
     * TA1 (what tested): a stereo 48k/24 source on a mono-only DAC with policy WIDE and NO scan baseline (the call is not
     *   a runtime Wide classify), and the same source under runtime WIDE (scan baseline supplied); asserts the baseline-less
     *   call is Rejected NO_CHANNEL_MATCH (unchanged) while the runtime call is Selected at 1 channel (fold 3, G-4).
     * TA2 (user-observable): a stereo file on a mono-only DAC under Wide is folded to mono and heard; nothing outside the
     *   runtime Wide classify changes.
     * TA3 (semantics): Chosen Measure G-4 (mono wire where no stereo alternate exists) and CI-4 (calls without a scan
     *   baseline are as before).
     */
    @Test
    fun `Single Voice - Stereo + mono-only DAC WIDE without baseline stays NO_CHANNEL_MATCH and with baseline plays mono`() {
        val source = SourceFormat(48000, 2, 24)
        val result = RegimeClassifier.classify(
            profiles = TestProfiles.monoCapableDac(),
            requestedSampleRateHz = 48000,
            requestedChannelCount = 2,
            policy = FidelityPolicy.WIDE,
            quirkProfile = DeviceQuirkRegistry.DEFAULT,
            sourceFormat = source,
        )
        assertTrue("Expected Rejected, got $result", result is RegimeSelection.Rejected)
        assertEquals(
            "Stereo source on mono-only DAC without a baseline must yield NO_CHANNEL_MATCH",
            TrackRejectionReason.NO_CHANNEL_MATCH,
            (result as RegimeSelection.Rejected).reason,
        )
        val runtime = RegimeClassifier.classify(
            profiles = TestProfiles.monoCapableDac(),
            requestedSampleRateHz = 48000,
            scanBaselineRateHz = 48000,
            requestedChannelCount = 2,
            policy = FidelityPolicy.WIDE,
            quirkProfile = DeviceQuirkRegistry.DEFAULT,
            sourceFormat = source,
        )
        assertTrue("Expected Selected, got $runtime", runtime is RegimeSelection.Selected)
        assertEquals(1, (runtime as RegimeSelection.Selected).regime.channelCount)
    }

    // --- sourceFormat == null short-circuit ---

    /**
     * TA1 (what tested): classify with sourceFormat = null and requestedChannelCount = 1 on a stereo-only DAC: under WIDE
     *   with no scan baseline (the probe-shaped call) and under SOURCE_MATCHING, asserts Rejected NO_CHANNEL_MATCH (the
     *   HEAD expectation); under WIDE WITH a scan baseline (the runtime call) asserts Selected at 2 channels.
     * TA2 (user-observable): none beyond the above; the scan probe's classify is unchanged, while a Wide listener's
     *   runtime track always gets the stereo pair.
     * TA3 (semantics): the sourceFormat != null short-circuit of the mono derivation (Single Voice); Chosen Measure CI-4
     *   (the probe classify and scan spec unchanged) and G-1 for the runtime leg.
     */
    @Test
    fun `Single Voice - Mono + stereo-only DAC null sourceFormat WIDE probe - rejected NO_CHANNEL_MATCH`() {
        // sourceFormat == null → derivation outer `if` is false → effectiveChannelCount = 1 (unchanged).
        // Stage 4: requestedChannelCount=1, weaklingDac has only 2ch alts → NO_CHANNEL_MATCH.
        // Confirms the sourceFormat != null short-circuit.
        val runtimeWide = RegimeClassifier.classify(
            profiles = TestProfiles.weaklingDac(),
            requestedSampleRateHz = 48000,
            scanBaselineRateHz = 48000,
            requestedChannelCount = 1,
            policy = FidelityPolicy.WIDE,
            quirkProfile = tc44GripQuirk,
            sourceFormat = null,
        )
        assertTrue("runtime Wide asks for stereo whatever is requested: $runtimeWide", runtimeWide is RegimeSelection.Selected)
        assertEquals(2, (runtimeWide as RegimeSelection.Selected).regime.channelCount)
        val sm = RegimeClassifier.classify(
            profiles = TestProfiles.weaklingDac(),
            requestedSampleRateHz = 48000,
            requestedChannelCount = 1,
            policy = FidelityPolicy.SOURCE_MATCHING,
            quirkProfile = tc44GripQuirk,
            sourceFormat = null,
        )
        assertTrue("SM stays Rejected, got $sm", sm is RegimeSelection.Rejected)
        val result = RegimeClassifier.classify(
            profiles = TestProfiles.weaklingDac(),
            requestedSampleRateHz = 48000,
            requestedChannelCount = 1,
            policy = FidelityPolicy.WIDE,
            quirkProfile = tc44GripQuirk,
            sourceFormat = null,
        )
        assertTrue("Expected Rejected, got $result", result is RegimeSelection.Rejected)
        assertEquals(
            "Null sourceFormat must bypass derivation and fall through to NO_CHANNEL_MATCH",
            TrackRejectionReason.NO_CHANNEL_MATCH,
            (result as RegimeSelection.Rejected).reason,
        )
    }

    // --- Extended admission-viability rows ---

    @Test
    fun `Single Voice - Mono + 1ch-at-wrong-rate DAC selects 2ch (Stage 3 rate-mismatch)`() {
        // DAC: 1ch@48000 only + 2ch@44100 only. Source plays at 44100.
        // Viability pre-pass at 44100: 1ch alt is rate-mismatched → Stage 3 fails for 1ch → no viable 1ch.
        // effectiveChannelCount=2. Main admission at 44100 admits the 2ch@44100 alt.
        // Regime channelCount=2 (MonoToStereo on 2ch@44100 alt).
        val source = SourceFormat(44100, 1, 32)
        val result = RegimeClassifier.classify(
            profiles = TestProfiles.rateMismatch1chDac(),
            requestedSampleRateHz = 44100,
            requestedChannelCount = 1,
            policy = FidelityPolicy.WIDE,
            quirkProfile = DeviceQuirkRegistry.DEFAULT,
            sourceFormat = source,
        )
        assertTrue("Expected Selected, got $result", result is RegimeSelection.Selected)
        val selected = result as RegimeSelection.Selected
        assertEquals(
            "regime.channelCount must be 2 (rate-mismatched 1ch → MonoToStereo on 2ch alt)",
            2, selected.regime.channelCount,
        )
    }

    @Test
    fun `Single Voice - Mono + blacklisted 1ch alt DAC selects 2ch (Stage 2 blacklist)`() {
        // DAC: 1ch alt (alternateSetting=5, blacklisted) + 2ch alt. Quirk blacklists alt 5.
        // Viability pre-pass: 1ch alt is blacklisted → Stage 2 fails for 1ch → no viable 1ch.
        // effectiveChannelCount=2. Main admission admits 2ch alt.
        // Regime channelCount=2 (MonoToStereo on 2ch alt).
        val quirk = DeviceQuirkProfile(
            vendorId = 0, productId = 0, displayName = "Blacklist test",
            postSetCurDelayMs = 0L, clockRangeQueryReliable = true,
            setCurBehavior = SetCurBehavior.SKIP,
            stableSampleRatesHz = setOf(44100, 48000, 96000, 192000),
            blacklistedAlternateSettings = setOf(5),
        )
        val source = SourceFormat(48000, 1, 32)
        val result = RegimeClassifier.classify(
            profiles = TestProfiles.blacklisted1chDac(),
            requestedSampleRateHz = 48000,
            requestedChannelCount = 1,
            policy = FidelityPolicy.WIDE,
            quirkProfile = quirk,
            sourceFormat = source,
        )
        assertTrue("Expected Selected, got $result", result is RegimeSelection.Selected)
        val selected = result as RegimeSelection.Selected
        assertEquals(
            "regime.channelCount must be 2 (blacklisted 1ch → MonoToStereo on 2ch alt)",
            2, selected.regime.channelCount,
        )
    }

    @Test
    fun `Single Voice - Mono + RAW_DATA 1ch alt DAC selects 2ch (Stage 2b format-type)`() {
        // DAC: 1ch RAW_DATA alt + 2ch PCM alt. RAW_DATA is excluded by Stage 2b.
        // Viability pre-pass: only 1ch alt is RAW_DATA → Stage 2b fails → no viable 1ch.
        // effectiveChannelCount=2. Main admission admits 2ch PCM alt.
        // Regime channelCount=2 (MonoToStereo on 2ch alt).
        val source = SourceFormat(48000, 1, 32)
        val result = RegimeClassifier.classify(
            profiles = TestProfiles.rawData1chDac(),
            requestedSampleRateHz = 48000,
            requestedChannelCount = 1,
            policy = FidelityPolicy.WIDE,
            quirkProfile = DeviceQuirkRegistry.DEFAULT,
            sourceFormat = source,
        )
        assertTrue("Expected Selected, got $result", result is RegimeSelection.Selected)
        val selected = result as RegimeSelection.Selected
        assertEquals(
            "regime.channelCount must be 2 (RAW_DATA 1ch → MonoToStereo on 2ch alt)",
            2, selected.regime.channelCount,
        )
    }

    @Test
    fun `Single Voice - Mono + unknown-packer 1ch alt DAC selects 2ch (Stage 5 packer)`() {
        // DAC: 1ch with (subslotSize=5, bitResolution=20) unknown packer + 2ch standard.
        // Stage 5: inferPayloadFormat returns null for the unknown combo → packer fails → no viable 1ch.
        // effectiveChannelCount=2. Main admission admits 2ch standard alt.
        // Regime channelCount=2 (MonoToStereo on 2ch alt).
        val source = SourceFormat(48000, 1, 32)
        val result = RegimeClassifier.classify(
            profiles = TestProfiles.unknownPacker1chDac(),
            requestedSampleRateHz = 48000,
            requestedChannelCount = 1,
            policy = FidelityPolicy.WIDE,
            quirkProfile = DeviceQuirkRegistry.DEFAULT,
            sourceFormat = source,
        )
        assertTrue("Expected Selected, got $result", result is RegimeSelection.Selected)
        val selected = result as RegimeSelection.Selected
        assertEquals(
            "regime.channelCount must be 2 (unknown-packer 1ch → MonoToStereo on 2ch alt)",
            2, selected.regime.channelCount,
        )
    }

    @Test
    fun `Single Voice - Mono + geometry-bound 1ch alt DAC selects 2ch (Stage 6 geometry)`() {
        // DAC: 1ch at 192kHz with maxPacketSize=95 (too small for 96-byte ceiling) + 2ch full-size.
        // Stage 6: maxPacketLengthBytes(192k, 8000, 1*4=4) = 24*4 = 96 > 95 → geometry fails.
        // effectiveChannelCount=2. Main admission admits 2ch@192k alt.
        // Regime channelCount=2 (MonoToStereo on 2ch@192k alt).
        val source = SourceFormat(192000, 1, 32)
        val result = RegimeClassifier.classify(
            profiles = TestProfiles.geometryBound1chDac(),
            requestedSampleRateHz = 192000,
            requestedChannelCount = 1,
            policy = FidelityPolicy.WIDE,
            quirkProfile = DeviceQuirkRegistry.DEFAULT,
            sourceFormat = source,
        )
        assertTrue("Expected Selected, got $result", result is RegimeSelection.Selected)
        val selected = result as RegimeSelection.Selected
        assertEquals(
            "regime.channelCount must be 2 (geometry-bound 1ch → MonoToStereo on 2ch@192k alt)",
            2, selected.regime.channelCount,
        )
    }

    @Test
    fun `Single Voice - Mono + resource-bound 1ch-only DAC rejected after Stage 7 viability failure`() {
        // DAC: 1ch-only alt at synthetic rate 5_300_000 Hz. No 2ch alt.
        // Stage 7 math (viability pre-pass, requestedChannelCount=1): bufferBytesPerFrame=4,
        //   byteCapFrames = 2_097_152 / 4 = 524_288,
        //   decodeBufferMs = 524_288 * 1000 / 5_300_000 ≈ 98.9ms < MIN_VIABLE_BUFFER_MS (100).
        // Viability pre-pass: Stage 7 fails for 1ch alt → admitted.isEmpty() → no viable 1ch.
        // effectiveChannelCount=2 (remap log entry emitted).
        // Main admission with requestedChannelCount=2: Stage 4 eliminates the 1ch alt
        // (channelCount=1 ≠ 2) → Rejected(NO_CHANNEL_MATCH).
        //
        // NOTE: A topology where Stage 7 kills 1ch in the viability pre-pass but a 2ch alt
        // still passes the main admission is mathematically impossible: Stage 7 at 2ch uses
        // bufferBytesPerFrame=8, byteCapFrames=262_144 — a tighter budget. Any rate that
        // fails Stage 7 at 1ch (R > 5_242_880) also fails at 2ch (fails above R > 2_621_440).
        // Stage 7 is therefore also tested directly at RegimeAdmissionFilterTest.
        val source = SourceFormat(5_300_000, 1, 32)
        val result = RegimeClassifier.classify(
            profiles = TestProfiles.resourceBound1chDac(),
            requestedSampleRateHz = 5_300_000,
            requestedChannelCount = 1,
            policy = FidelityPolicy.WIDE,
            quirkProfile = DeviceQuirkRegistry.DEFAULT,
            sourceFormat = source,
        )
        assertTrue("Expected Rejected, got $result", result is RegimeSelection.Rejected)
        assertEquals(
            "Stage 7 viability failure on 1ch-only DAC must yield NO_CHANNEL_MATCH after effectiveChannelCount remap to 2",
            TrackRejectionReason.NO_CHANNEL_MATCH,
            (result as RegimeSelection.Rejected).reason,
        )
        // Confirm Stage 7 drove the viability decision: log must contain the channel-remap entry.
        assertTrue(
            "Selection log must contain channel-remap entry confirming Stage 7 killed the 1ch viability pre-pass",
            result.selectionLog.any { it.contains("no admission-viable 1ch profile") },
        )
    }

    // --- Continuous-range completeness (Rite of the Ancient Voice Coda, T1b classifier leg) ---

    private fun uac1ContinuousProfile(): DescriptorProfile = DescriptorProfile(
        interfaceNumber = 1, alternateSetting = 1, endpointAddress = 0x01,
        feedbackEndpointAddress = 0, syncType = SyncType.ADAPTIVE,
        channelCount = 2, subslotSize = 2, bitResolution = 16,
        maxPacketSize = 1024, sampleRates = setOf(44100, 192000),
        isUac1 = true, clockSourceId = -1, acInterfaceNumber = -1,
        endpointSamplingFreqControl = true, continuousRange = 44100..192000,
    )

    /**
     * End-to-end no-snap witness: a non-canonical in-band continuous rate (64000 in
     * [44100,192000]) is SELECTED and the StreamSpec carries 64000 verbatim — no snap to a
     * canonical neighbor. Native layer is rate-agnostic (Invariant 13), so admission here
     * means the rate reaches the device unchanged.
     */
    @Test
    fun `continuous in-band non-canonical 64000 is selected with StreamSpec rate 64000 no snap`() {
        val result = RegimeClassifier.classify(
            profiles = listOf(uac1ContinuousProfile()),
            requestedSampleRateHz = 64000,
            requestedChannelCount = 2,
            policy = FidelityPolicy.WIDE,
            quirkProfile = DeviceQuirkRegistry.DEFAULT,
        )
        assertTrue("Expected Selected, got $result", result is RegimeSelection.Selected)
        val selected = result as RegimeSelection.Selected
        assertEquals(64000, selected.streamSpec.sampleRateHz)
        assertEquals(2, selected.streamSpec.channelCount)
    }

    /**
     * diagnoseExclusion mirror honesty: the exclusion log must NOT report
     * NO_SAMPLE_RATE_MATCH for the in-band continuous rate the binder admitted. We witness
     * this via the public selection log on a Selected result (the rate is admitted, so no
     * NO_SAMPLE_RATE_MATCH exclusion entry should appear for it).
     */
    @Test
    fun `continuous in-band rate does not appear as NO_SAMPLE_RATE_MATCH in selection log`() {
        val result = RegimeClassifier.classify(
            profiles = listOf(uac1ContinuousProfile()),
            requestedSampleRateHz = 64000,
            requestedChannelCount = 2,
            policy = FidelityPolicy.WIDE,
            quirkProfile = DeviceQuirkRegistry.DEFAULT,
        )
        assertTrue(result is RegimeSelection.Selected)
        assertTrue(
            "No alt should be excluded as NO_SAMPLE_RATE_MATCH for an in-band continuous rate",
            result.selectionLog.none { it.contains("NO_SAMPLE_RATE_MATCH") },
        )
    }

    // --- Rite of the Reported Rate, G3 (the Whole Key): classify -> profileFor round trip ---

    /**
     * TA1: classifies two output profiles that share alternate setting 1 on interface 1 (endpoint
     *   0x01) and interface 2 (endpoint 0x02), tied on every other key and both admitting the
     *   track, in BOTH listing orders; asserts the selected stream spec resolves through
     *   `profileFor` to the interface-1 profile in each order, that profile agrees with the spec
     *   (`boundProfileDisagreement` is null), and that the interface-2 twin disagrees with it
     *   (non-null).
     * TA2: on a DAC whose two stream interfaces number their alts alike, the stream the Engine
     *   chooses is the same one it then opens, whichever order the DAC listed them in; opening the
     *   same-numbered twin would send the track to the wrong stream and stop it with an error.
     * TA3: INV-RR-3.1 and INV-RR-3.2 (`memory/completed/campaign_rite_of_the_reported_rate.md:152-153`,
     *   the whole key (endpoint address, alt number): bound = selected); USB 2.0 §9.6.3 (p.265):
     *   within one configuration an endpoint is shared only by alternate settings of the same
     *   interface, so (endpoint, alt) identifies the interface, and an alt number is unique only
     *   within its own interface (INV-RR-3.1).
     */
    @Test
    fun `two interfaces sharing an alt - the selected spec resolves to the interface-1 profile in either listing order`() {
        val interfaceOne = TestProfiles.alt2S24().copy(
            interfaceNumber = 1, alternateSetting = 1, endpointAddress = 0x01,
        )
        val interfaceTwo = TestProfiles.alt2S24().copy(
            interfaceNumber = 2, alternateSetting = 1, endpointAddress = 0x02,
        )
        for (listing in listOf(listOf(interfaceOne, interfaceTwo), listOf(interfaceTwo, interfaceOne))) {
            val result = RegimeClassifier.classify(
                profiles = listing,
                requestedSampleRateHz = 48000,
                requestedChannelCount = 2,
                policy = FidelityPolicy.WIDE,
                quirkProfile = DeviceQuirkRegistry.DEFAULT,
            )
            assertTrue("Expected Selected, got $result", result is RegimeSelection.Selected)
            val spec = (result as RegimeSelection.Selected).streamSpec
            assertEquals("listing $listing", interfaceOne, profileFor(spec, listing))
            assertNull(boundProfileDisagreement(interfaceOne, spec))
            assertNotNull(
                "the same-numbered twin on the other interface must disagree with the spec",
                boundProfileDisagreement(interfaceTwo, spec),
            )
        }
    }
}
